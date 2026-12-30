// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.mlsgroups

import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestWatcher
import org.junit.runner.Description
import org.ramflux.data.AccountAccessRepository
import org.ramflux.data.AccountCatalog
import org.ramflux.data.AccountSetupAction
import org.ramflux.data.AccountSummary
import org.ramflux.data.AppLockPhase
import org.ramflux.data.ClientFailureKind
import org.ramflux.data.ClientFeature
import org.ramflux.data.ClientOutcome
import org.ramflux.data.ClientPhase
import org.ramflux.data.ClientProblem
import org.ramflux.data.ClientResult
import org.ramflux.data.ClientSessionRepository
import org.ramflux.data.ClientSnapshot
import org.ramflux.data.MlsGroup
import org.ramflux.data.MlsGroupCatchUp
import org.ramflux.data.MlsGroupPage
import org.ramflux.data.MlsGroupPending
import org.ramflux.data.MlsGroupPush
import org.ramflux.data.MlsGroupRepository
import org.ramflux.data.MlsGroupRole
import org.ramflux.data.MlsGroupSession
import org.ramflux.data.MlsGroupSignal
import org.ramflux.data.UnavailableMlsGroups

@OptIn(ExperimentalCoroutinesApi::class)
class MlsGroupsViewModelTest {
    @get:Rule val main = object : TestWatcher() {
        override fun starting(description: Description) {
            Dispatchers.setMain(StandardTestDispatcher())
        }

        override fun finished(description: Description) {
            Dispatchers.resetMain()
        }
    }

    private fun group(id: String, name: String) = MlsGroup(
        groupId = id,
        name = name,
        members = 3L,
        agents = 0L,
        approval = false,
        myRole = MlsGroupRole.MEMBER,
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
        lastLogSeq = 1L,
        lastActivityAt = 1_700_000_000L,
        unread = 0L,
        unreadMentions = 0L,
        readLogSeq = 1L,
        lastPost = null
    )

    private fun TestScope.observe(vm: MlsGroupsViewModel) {
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect() }
    }

    @Test fun suspendWindowSkipsNoClientCallsAndResumeAutoRecoversWhileLiveFailureSurfaces() = runTest(timeout = 5.seconds) {
        val noClient = ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, -1, ClientOutcome.NONE))
        val clientSession = object : ClientSessionRepository {
            override val status = MutableStateFlow(ClientSnapshot(ClientPhase.OPEN, generation = 1, appLock = AppLockPhase.OPEN))
            override suspend fun foreground() = Unit
            override suspend fun background() = Unit
            override suspend fun availability(feature: ClientFeature): ClientResult<Unit> = ClientResult.Ready(Unit)
        }
        var accountReads = 0
        var accountResult: ClientResult<AccountCatalog> = ClientResult.Ready(
            AccountCatalog(listOf(AccountSummary("a", "Work", true, "unlocked")), "a")
        )
        val accounts = object : AccountAccessRepository {
            override val revisions: Flow<Int> = MutableSharedFlow()
            override suspend fun list(): ClientResult<AccountCatalog> {
                accountReads++
                return accountResult
            }
            override suspend fun select(id: String): ClientResult<Unit> = ClientResult.Ready(Unit)
            override suspend fun setup(action: AccountSetupAction): ClientResult<Unit> = ClientResult.Ready(Unit)
        }
        var groupListCalls = 0
        var groupListResult: ClientResult<MlsGroupPage<MlsGroup>> = ClientResult.Ready(
            MlsGroupPage(listOf(group("g1", "QA-Group-R4")), null)
        )
        val repo = object : MlsGroupRepository by UnavailableMlsGroups {
            override suspend fun list(account: String, cursor: String?): ClientResult<MlsGroupPage<MlsGroup>> {
                groupListCalls++
                return groupListResult
            }
            override suspend fun pendingJoins(account: String): ClientResult<List<MlsGroupPending>> = ClientResult.Ready(emptyList())
            override fun events(account: String): Flow<MlsGroupSignal> = emptyFlow()
        }
        val mlsSession = MlsGroupSession(repo, backgroundScope)
        val vm = MlsGroupsViewModel(mlsSession, accounts = accounts, clientSession = clientSession)
        observe(vm)
        runCurrent()
        assertTrue(vm.state.value.loaded)
        assertNull(vm.state.value.failure)
        assertEquals(listOf("g1"), vm.state.value.rows.map { it.id })

        // Background suspend + appLock UNKNOWN emissions must NOT fire account.list or group.list.
        accountResult = noClient
        groupListResult = noClient
        val accountReadsBeforeSuspend = accountReads
        val groupCallsBeforeSuspend = groupListCalls
        clientSession.status.value = ClientSnapshot(ClientPhase.OPEN, generation = 1, suspending = true, appLock = AppLockPhase.UNKNOWN)
        runCurrent()
        clientSession.status.value = ClientSnapshot(ClientPhase.OPEN, generation = 1, suspended = true, appLock = AppLockPhase.UNKNOWN)
        runCurrent()
        vm.onAction(MlsGroupsAction.Refresh)
        runCurrent()
        assertEquals("must not call account.list during suspend window", accountReadsBeforeSuspend, accountReads)
        assertEquals("must not call group.list during suspend window", groupCallsBeforeSuspend, groupListCalls)
        assertNull(vm.state.value.failure)
        assertEquals(listOf("g1"), vm.state.value.rows.map { it.id })

        // Resume completes (suspended: true -> false, same generation): auto-reloads with ZERO manual Retry.
        accountResult = ClientResult.Ready(AccountCatalog(listOf(AccountSummary("a", "Work", true, "unlocked")), "a"))
        groupListResult = ClientResult.Ready(MlsGroupPage(listOf(group("g1", "QA-Group-R4"), group("g2", "QA-Group-01")), null))
        clientSession.status.value = ClientSnapshot(ClientPhase.OPEN, generation = 1, suspended = false, appLock = AppLockPhase.OPEN)
        runCurrent()
        assertNull(vm.state.value.failure)
        assertEquals(listOf("g1", "g2"), vm.state.value.rows.map { it.id })

        // Negative control: genuine failure while already OPEN && !suspended MUST surface error state.
        val realFault = ClientResult.Failed(
            ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.NONE, statusName = "unexpected_fault")
        )
        groupListResult = realFault
        vm.onAction(MlsGroupsAction.Refresh)
        runCurrent()
        assertNotNull("genuine live group.list failure must surface error card", vm.state.value.failure)

        // Positive control 2: even if a failure existed prior to suspend, resuming auto-clears and reloads cleanly.
        clientSession.status.value = ClientSnapshot(ClientPhase.OPEN, generation = 1, suspended = true, appLock = AppLockPhase.UNKNOWN)
        runCurrent()
        groupListResult = ClientResult.Ready(MlsGroupPage(listOf(group("g1", "QA-Group-R4"), group("g2", "QA-Group-01")), null))
        clientSession.status.value = ClientSnapshot(ClientPhase.OPEN, generation = 1, suspended = false, appLock = AppLockPhase.OPEN)
        runCurrent()
        assertNull("resume must clear prior error and reload automatically", vm.state.value.failure)
        assertEquals(listOf("g1", "g2"), vm.state.value.rows.map { it.id })
    }

    @Test fun lastPostProjectsVoiceNoteDurationAndKeepsRegularAttachmentDistinct() = runTest(timeout = 5.seconds) {
        val voiceGroup = group("g-voice", "Voice Group").copy(
            lastPost = org.ramflux.data.MlsGroupLastPost(
                logSeq = 5L,
                kind = org.ramflux.data.MlsGroupPostKind.ATTACHMENT,
                author = null,
                snippet = null,
                appendedAt = 1_700_000_000L,
                voiceNote = true,
                durationMs = 450L,
                durationText = null
            )
        )
        val fileGroup = group("g-file", "File Group").copy(
            lastPost = org.ramflux.data.MlsGroupLastPost(
                logSeq = 6L,
                kind = org.ramflux.data.MlsGroupPostKind.ATTACHMENT,
                author = null,
                snippet = null,
                appendedAt = 1_700_000_001L,
                voiceNote = false
            )
        )
        val repo = object : MlsGroupRepository by UnavailableMlsGroups {
            override suspend fun list(account: String, cursor: String?): ClientResult<MlsGroupPage<MlsGroup>> =
                ClientResult.Ready(MlsGroupPage(listOf(voiceGroup, fileGroup), null))
            override suspend fun pendingJoins(account: String): ClientResult<List<MlsGroupPending>> = ClientResult.Ready(emptyList())
            override fun events(account: String): Flow<MlsGroupSignal> = emptyFlow()
        }
        val mlsSession = MlsGroupSession(repo, backgroundScope)
        val vm = MlsGroupsViewModel(mlsSession)
        observe(vm)
        vm.onAction(MlsGroupsAction.Open("a"))
        runCurrent()

        val byId = vm.state.value.rows.associateBy { it.id }
        assertEquals(2, byId.size)
        val voiceRow = byId.getValue("g-voice")
        assertTrue(voiceRow.voiceNotePreview)
        assertEquals("0:01", voiceRow.voiceNoteDuration)
        assertEquals(false, voiceRow.attachmentPreview)

        // Negative control: regular attachment last_post keeps attachmentPreview=true and voiceNotePreview=false.
        val fileRow = byId.getValue("g-file")
        assertEquals(false, fileRow.voiceNotePreview)
        assertNull(fileRow.voiceNoteDuration)
        assertTrue(fileRow.attachmentPreview)
    }

    @Test
    fun filtersArchivedAndHiddenGroupsAndDispatchesArchiveHideAndConfirmedPurge() = runTest(timeout = 5.seconds) {
        val archivedCalls = mutableListOf<Pair<String, Boolean>>()
        val hiddenCalls = mutableListOf<Pair<String, Boolean>>()
        val purgedCalls = mutableListOf<String>()
        val activeGroup = group("g-active", "Active Group")
        val archivedGroup = group("g-arch", "Archived Group").copy(archived = true)
        val hiddenGroup = group("g-hid", "Hidden Group").copy(hidden = true)
        val repo = object : MlsGroupRepository by UnavailableMlsGroups {
            override suspend fun list(account: String, cursor: String?): ClientResult<MlsGroupPage<MlsGroup>> =
                ClientResult.Ready(MlsGroupPage(listOf(activeGroup, archivedGroup, hiddenGroup), null))

            override suspend fun pendingJoins(account: String): ClientResult<List<MlsGroupPending>> = ClientResult.Ready(emptyList())

            override suspend fun setArchived(account: String, groupId: String, archived: Boolean): ClientResult<Unit> {
                archivedCalls += groupId to archived
                return ClientResult.Ready(Unit)
            }

            override suspend fun setHidden(account: String, groupId: String, hidden: Boolean): ClientResult<Unit> {
                hiddenCalls += groupId to hidden
                return ClientResult.Ready(Unit)
            }

            override suspend fun purgeGroup(account: String, groupId: String): ClientResult<Unit> {
                purgedCalls += groupId
                return ClientResult.Ready(Unit)
            }

            override fun events(account: String): Flow<MlsGroupSignal> = emptyFlow()
        }
        val mlsSession = MlsGroupSession(repo, backgroundScope)
        val vm = MlsGroupsViewModel(mlsSession)
        observe(vm)
        vm.onAction(MlsGroupsAction.Open("a"))
        runCurrent()

        // Groups tab renders ONLY active (!archived && !hidden) groups.
        assertEquals(listOf("g-active"), vm.state.value.rows.map { it.id })

        // AskDeleteGroup opens confirmation dialog without calling purgeGroup yet (negative control).
        vm.onAction(MlsGroupsAction.AskDeleteGroup("g-active"))
        runCurrent()
        assertEquals("g-active", vm.state.value.confirmDeleteGroup?.id)
        assertTrue(purgedCalls.isEmpty())
        vm.onAction(MlsGroupsAction.DismissDeleteGroup)
        runCurrent()
        assertNull(vm.state.value.confirmDeleteGroup)
        assertTrue(purgedCalls.isEmpty())

        // ArchiveGroup removes row from active list and calls setArchived(true).
        vm.onAction(MlsGroupsAction.ArchiveGroup("g-active"))
        runCurrent()
        assertEquals(listOf("g-active" to true), archivedCalls)
        assertTrue(vm.state.value.rows.isEmpty())

        // Reload, then HideGroup removes row and calls setHidden(true).
        vm.onAction(MlsGroupsAction.Refresh)
        runCurrent()
        assertEquals(listOf("g-active"), vm.state.value.rows.map { it.id })
        vm.onAction(MlsGroupsAction.HideGroup("g-active"))
        runCurrent()
        assertEquals(listOf("g-active" to true), hiddenCalls)
        assertTrue(vm.state.value.rows.isEmpty())

        // Reload, then ConfirmDeleteGroup calls purgeGroup and removes row.
        vm.onAction(MlsGroupsAction.Refresh)
        runCurrent()
        vm.onAction(MlsGroupsAction.AskDeleteGroup("g-active"))
        vm.onAction(MlsGroupsAction.ConfirmDeleteGroup)
        runCurrent()
        assertEquals(listOf("g-active"), purgedCalls)
        assertTrue(vm.state.value.rows.isEmpty())
    }
}
