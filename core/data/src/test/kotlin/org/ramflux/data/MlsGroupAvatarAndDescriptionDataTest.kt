// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data

import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class MlsGroupAvatarAndDescriptionDataTest {
    private fun baseGroup(
        id: String = "g1",
        name: String = "Core Team",
        role: MlsGroupRole = MlsGroupRole.OWNER,
        avatar: MlsGroupAvatar? = null,
        description: String = "",
        lastLogSeq: Long = 10L,
        lastActivityAt: Long = 1_700_000_000L,
    ) = MlsGroup(
        groupId = id,
        name = name,
        members = 4L,
        agents = 1L,
        approval = true,
        myRole = role,
        hostNode = null,
        hostIpVisible = false,
        push = MlsGroupPush.ALL,
        catchUp = MlsGroupCatchUp.IDLE,
        catchUpDone = 0L,
        catchUpTotal = 0L,
        privacyDelayArmed = false,
        privacySendAfter = null,
        quotaPost = null,
        quotaCommit = null,
        lastLogSeq = lastLogSeq,
        lastActivityAt = lastActivityAt,
        unread = 0L,
        unreadMentions = 0L,
        readLogSeq = lastLogSeq,
        lastPost = null,
        avatar = avatar,
        description = description,
    )

    @Test
    fun replacingGroupAvatarAtIdenticalPathInvalidatesStaleResolvedAvatarAndRefetchesNewAvatarId() = runTest(timeout = 5.seconds) {
        val sameLocalPath = "/tmp/account-cache/group-g1-avatar.png"
        val bus = MutableSharedFlow<MlsGroupSignal>(extraBufferCapacity = 16)
        var currentGroup = baseGroup(avatar = MlsGroupAvatar("av-1", 100L))
        var avatarGetCalls = 0
        var holdSecondGet: CompletableDeferred<Unit>? = null

        val repo = object : MlsGroupRepository by UnavailableMlsGroups {
            override suspend fun list(account: String, cursor: String?): ClientResult<MlsGroupPage<MlsGroup>> =
                ClientResult.Ready(MlsGroupPage(listOf(currentGroup), null))

            override suspend fun info(account: String, groupId: String): ClientResult<MlsGroup> =
                ClientResult.Ready(currentGroup)

            override suspend fun pendingJoins(account: String): ClientResult<List<MlsGroupPending>> =
                ClientResult.Ready(emptyList())

            override suspend fun avatarGet(account: String, groupId: String): ClientResult<MlsGroupAvatarFile> {
                avatarGetCalls += 1
                holdSecondGet?.await()
                return ClientResult.Ready(MlsGroupAvatarFile(currentGroup.avatar, sameLocalPath))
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
            ): ClientResult<String> = ClientResult.Ready("prep-${avatarGetCalls + 1}")

            override suspend fun avatarSet(account: String, groupId: String, prepareId: String): ClientResult<MlsGroupAvatarSet> {
                val next = MlsGroupAvatar("av-2", 200L)
                currentGroup = currentGroup.copy(avatar = next, lastLogSeq = 11L, lastActivityAt = 1_700_000_050L)
                return ClientResult.Ready(MlsGroupAvatarSet(11L, next))
            }

            override suspend fun avatarClear(account: String, groupId: String): ClientResult<MlsGroupAvatarSet> {
                currentGroup = currentGroup.copy(avatar = null, lastLogSeq = 12L, lastActivityAt = 1_700_000_100L)
                return ClientResult.Ready(MlsGroupAvatarSet(12L, null))
            }

            override fun events(account: String): Flow<MlsGroupSignal> = bus
        }

        val session = MlsGroupSession(repo, backgroundScope)
        session.watch("acc")
        session.loadGroups("acc")
        session.loadInfo("acc", "g1")
        runCurrent()

        val initialInfo = session.info("acc", "g1").first()
        assertEquals("av-1", initialInfo.avatarId)
        assertEquals(sameLocalPath, initialInfo.avatarPath)
        assertEquals(MlsResolvedAvatar("av-1", sameLocalPath), session.resolvedAvatars("acc").first()["g1"])
        assertEquals("av-1", session.liveStates("acc").first()["g1"]?.avatarId)
        assertEquals("watch must be subscribed before emitting settings event", 1, bus.subscriptionCount.value)
        val callsAfterInitial = avatarGetCalls
        assertTrue(callsAfterInitial >= 1)

        // Hold `group.avatar.get` when peer `settings` event replaces `av-1` -> `av-3` to prove immediate invalidation!
        val gate = CompletableDeferred<Unit>()
        holdSecondGet = gate
        val peerAvatar = MlsGroupAvatar("av-3", 300L)
        currentGroup = currentGroup.copy(avatar = peerAvatar, lastLogSeq = 15L)
        bus.emit(
            MlsGroupSignal.Service(
                "g1",
                MlsGroupPost(
                    logSeq = 15L,
                    postId = "",
                    author = null,
                    appendedAt = 1_700_000_200L,
                    kind = MlsGroupPostKind.SETTINGS,
                    text = null,
                    replyTo = null,
                    mentions = emptyList(),
                    state = MlsGroupPostState.Sent(15L),
                    changes = emptyList(),
                    settingsName = null,
                    settingsApproval = null,
                    by = null,
                    settingsAvatar = peerAvatar,
                ),
            ),
        )
        runCurrent()

        // Negative control: while `group.avatar.get` for `av-3` is still in flight, stale `av-1` path MUST NOT be served!
        val inFlightInfo = session.info("acc", "g1").first()
        assertEquals("av-3", inFlightInfo.avatarId)
        assertNull("stale av-1 path must be invalidated immediately when avatarId changes", inFlightInfo.avatarPath)
        assertNull(session.resolvedAvatars("acc").first()["g1"])

        // Release `group.avatar.get`: session re-fetches even though old path was non-null and new path string is identical.
        holdSecondGet = null
        gate.complete(Unit)
        runCurrent()

        assertTrue("group.avatar.get must be called again on avatarId change", avatarGetCalls > callsAfterInitial)
        val refreshedInfo = session.info("acc", "g1").first()
        assertEquals("av-3", refreshedInfo.avatarId)
        assertEquals(sameLocalPath, refreshedInfo.avatarPath)
        assertEquals(MlsResolvedAvatar("av-3", sameLocalPath), session.resolvedAvatars("acc").first()["g1"])
        assertEquals("av-3", session.liveStates("acc").first()["g1"]?.avatarId)

        // Direct admin upload replacement (`av-3` -> `av-2`) also updates resolved avatar & liveStates immediately.
        val callsBeforeUpload = avatarGetCalls
        val uploaded = session.uploadAvatar("acc", "g1", byteArrayOf(1, 2, 3, 4))
        assertTrue(uploaded is ClientResult.Ready)
        runCurrent()
        assertTrue(avatarGetCalls > callsBeforeUpload)
        assertEquals(MlsResolvedAvatar("av-2", sameLocalPath), session.resolvedAvatars("acc").first()["g1"])
        assertEquals("av-2", session.info("acc", "g1").first().avatarId)

        // Clear avatar clears `avatarId`, `avatarPath`, and `resolvedAvatars`.
        assertTrue(session.clearAvatar("acc", "g1") is ClientResult.Ready)
        runCurrent()
        assertNull(session.info("acc", "g1").first().avatarId)
        assertNull(session.info("acc", "g1").first().avatarPath)
        assertNull(session.resolvedAvatars("acc").first()["g1"])
    }

    @Test
    fun setGroupDescriptionUpdatesAndClearsWhileEnforcingAdminAndLengthNegativeControls() = runTest(timeout = 5.seconds) {
        val bus = MutableSharedFlow<MlsGroupSignal>(extraBufferCapacity = 16)
        var currentGroup = baseGroup(role = MlsGroupRole.ADMIN, description = "")
        val recordedDescriptions = mutableListOf<String>()

        val repo = object : MlsGroupRepository by UnavailableMlsGroups {
            override suspend fun list(account: String, cursor: String?): ClientResult<MlsGroupPage<MlsGroup>> =
                ClientResult.Ready(MlsGroupPage(listOf(currentGroup), null))

            override suspend fun info(account: String, groupId: String): ClientResult<MlsGroup> =
                ClientResult.Ready(currentGroup)

            override suspend fun pendingJoins(account: String): ClientResult<List<MlsGroupPending>> =
                ClientResult.Ready(emptyList())

            override suspend fun setDescription(account: String, groupId: String, description: String): ClientResult<MlsGroupCommit> {
                recordedDescriptions += description
                currentGroup = currentGroup.copy(description = description, lastLogSeq = currentGroup.lastLogSeq + 1L)
                return ClientResult.Ready(MlsGroupCommit(currentGroup.lastLogSeq))
            }

            override fun events(account: String): Flow<MlsGroupSignal> = bus
        }

        val session = MlsGroupSession(repo, backgroundScope)
        session.watch("acc")
        session.loadGroups("acc")
        session.loadInfo("acc", "g1")
        runCurrent()
        assertEquals(1, bus.subscriptionCount.value)

        // 1. Admin sets multiline description (outer whitespace trimmed, internal `\n` preserved).
        val setRes = session.setGroupDescription("acc", "g1", "  Line 1\nLine 2  ")
        assertTrue(setRes is ClientResult.Ready)
        runCurrent()
        assertEquals(listOf("Line 1\nLine 2"), recordedDescriptions)
        assertEquals("Line 1\nLine 2", session.info("acc", "g1").first().group?.description)
        assertEquals("Line 1\nLine 2", session.groups("acc").first().rows.single().description)

        // 2. Rename-only settings event updates name and MUST NOT wipe existing description.
        currentGroup = currentGroup.copy(name = "Renamed Team")
        bus.emit(
            MlsGroupSignal.Service(
                "g1",
                MlsGroupPost(
                    logSeq = 20L,
                    postId = "",
                    author = null,
                    appendedAt = 1_700_000_300L,
                    kind = MlsGroupPostKind.SETTINGS,
                    text = null,
                    replyTo = null,
                    mentions = emptyList(),
                    state = MlsGroupPostState.Sent(20L),
                    changes = emptyList(),
                    settingsName = "Renamed Team",
                    settingsApproval = null,
                    by = null,
                    settingsDescription = null,
                ),
            ),
        )
        runCurrent()
        assertEquals("Renamed Team", session.info("acc", "g1").first().group?.name)
        assertEquals("Line 1\nLine 2", session.info("acc", "g1").first().group?.description)

        // 2b. Peer description settings event updates live info & list description immediately.
        currentGroup = currentGroup.copy(description = "Peer line A\nPeer line B")
        bus.emit(
            MlsGroupSignal.Service(
                "g1",
                MlsGroupPost(
                    logSeq = 21L,
                    postId = "",
                    author = null,
                    appendedAt = 1_700_000_350L,
                    kind = MlsGroupPostKind.SETTINGS,
                    text = null,
                    replyTo = null,
                    mentions = emptyList(),
                    state = MlsGroupPostState.Sent(21L),
                    changes = emptyList(),
                    settingsName = null,
                    settingsApproval = null,
                    by = null,
                    settingsDescription = "Peer line A\nPeer line B",
                ),
            ),
        )
        runCurrent()
        assertEquals("Peer line A\nPeer line B", session.info("acc", "g1").first().group?.description)
        assertEquals("Peer line A\nPeer line B", session.groups("acc").first().rows.single().description)

        // 3. Admin clears description to `""`.
        val clearRes = session.setGroupDescription("acc", "g1", "   ")
        assertTrue(clearRes is ClientResult.Ready)
        runCurrent()
        assertEquals(listOf("Line 1\nLine 2", ""), recordedDescriptions)
        assertEquals("", session.info("acc", "g1").first().group?.description)

        // 4. Negative control A: > 512 Unicode scalar values fails closed (`bad_request`) with zero repository calls.
        val tooLong = session.setGroupDescription("acc", "g1", "a".repeat(513))
        assertTrue(tooLong is ClientResult.Failed)
        assertEquals("bad_request", (tooLong as ClientResult.Failed).problem.statusName)
        assertEquals(2, recordedDescriptions.size)

        // 5. Negative control B: non-admin member (`MlsGroupRole.MEMBER`) fails closed (`not_admin`) with zero repository calls.
        currentGroup = currentGroup.copy(myRole = MlsGroupRole.MEMBER)
        session.loadInfo("acc", "g1")
        runCurrent()
        val nonAdmin = session.setGroupDescription("acc", "g1", "Unauthorized edit")
        assertTrue(nonAdmin is ClientResult.Failed)
        assertEquals("not_admin", (nonAdmin as ClientResult.Failed).problem.statusName)
        assertEquals("non-admin must trigger zero repository calls", 2, recordedDescriptions.size)
    }
}
