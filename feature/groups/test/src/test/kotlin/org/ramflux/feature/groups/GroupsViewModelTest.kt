// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Span Brain

package org.ramflux.feature.groups
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestWatcher
import org.junit.runner.Description
import org.ramflux.data.*
import org.ramflux.feature.mlsgroups.MlsCreateAction
import org.ramflux.feature.mlsgroups.MlsCreateEvent
import org.ramflux.feature.mlsgroups.MlsCreateViewModel
import org.ramflux.feature.mlsgroups.MlsGroupsAction
import org.ramflux.feature.mlsgroups.MlsGroupsViewModel
import org.ramflux.feature.mlsgroups.MlsInfoAction
import org.ramflux.feature.mlsgroups.MlsInfoAdminUi
import org.ramflux.feature.mlsgroups.MlsInfoEvent
import org.ramflux.feature.mlsgroups.MlsInfoViewModel
import org.ramflux.feature.mlsgroups.MlsInviteAction
import org.ramflux.feature.mlsgroups.MlsInviteEvent
import org.ramflux.feature.mlsgroups.MlsInviteViewModel
import org.ramflux.feature.mlsgroups.MlsMemberActionKind
import org.ramflux.feature.mlsgroups.MlsMemberDoneUi
import org.ramflux.feature.mlsgroups.MlsMemberSentUi
import org.ramflux.feature.mlsgroups.MlsMembersAction
import org.ramflux.feature.mlsgroups.MlsMembersEvent
import org.ramflux.feature.mlsgroups.MlsMembersUi
import org.ramflux.feature.mlsgroups.MlsMembersViewModel
import org.ramflux.feature.mlsgroups.MlsRequestsAction
import org.ramflux.feature.mlsgroups.MlsRequestsEvent
import org.ramflux.feature.mlsgroups.MlsRequestsViewModel
import org.ramflux.feature.mlsgroups.MlsSettingsAction
import org.ramflux.feature.mlsgroups.MlsSettingsEvent
import org.ramflux.feature.mlsgroups.MlsSettingsUi
import org.ramflux.feature.mlsgroups.MlsSettingsViewModel
@OptIn(ExperimentalCoroutinesApi::class)
class GroupsViewModelTest {
    @get:Rule val main = object : TestWatcher() {
        override fun starting(description: Description) {
            Dispatchers.setMain(StandardTestDispatcher())
        }
        override fun finished(description: Description) {
            Dispatchers.resetMain()
        }
    }
    private fun TestScope.load(
        repo: FakeGroups,
        accounts: FakeGroupAccounts = FakeGroupAccounts(),
        session: FakeGroupSession = FakeGroupSession(),
        people: FakeGroupContacts = FakeGroupContacts()
    ): GroupsViewModel {
        val vm = GroupsViewModel(repo, people, accounts, session)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect() }
        runCurrent()
        vm.onAction(GroupsAction.Visible(true))
        runCurrent()
        return vm
    }
    private fun TestScope.confirm(vm: GroupsViewModel) {
        runCurrent()
        vm.onAction(GroupsAction.Confirm)
        runCurrent()
    }

    @Test fun creationNeedsHostConfirmThenReadbackAndCanonicalConversationBeforeOneNavigation() = runTest(timeout = 5.seconds) {
        val repo = FakeGroups()
        val vm = load(repo)
        val events = mutableListOf<GroupsEvent>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.events.collect { events.add(it) } }
        vm.onAction(GroupsAction.Page(GroupsPage.CREATE))
        runCurrent()
        vm.onAction(GroupsAction.Name("New group"))
        vm.onAction(GroupsAction.Create)
        assertTrue(repo.changes.isEmpty())
        confirm(vm)
        assertEquals(1, repo.changes.size)
        assertEquals(listOf(GroupsEvent.OpenChat("a", "canonical", repo.changes.single().second.group)), events)
        assertFalse(repo.changes.single().first.isBlank())
    }

    @Test fun pendingOwnerAndFailedReadbackNeverNavigate() = runTest(timeout = 5.seconds) {
        val repo = FakeGroups().apply { outcome = ClientResult.Ready(GroupOutcome("g", true, false, "r")) }
        val vm = load(repo)
        val events = mutableListOf<GroupsEvent>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.events.collect { events.add(it) } }
        vm.onAction(GroupsAction.Page(GroupsPage.CREATE))
        runCurrent()
        vm.onAction(GroupsAction.Name("Name"))
        vm.onAction(GroupsAction.Create)
        confirm(vm)
        assertTrue(events.isEmpty())
        assertNotNull(vm.state.value.notice)
        repo.outcome = ClientResult.Ready(GroupOutcome("g", false, false, null))
        repo.detailing = { ClientResult.Failed(ClientProblem(ClientFailureKind.STORAGE, 8, ClientOutcome.NONE)) }
        vm.onAction(GroupsAction.Create)
        confirm(vm)
        assertTrue(events.isEmpty())
        assertNotNull(vm.state.value.problem)
    }

    @Test fun invalidationRevokesConfirmationAndMemberControlsUntilAuthoritativeRefresh() = runTest(timeout = 5.seconds) {
        val repo = FakeGroups()
        val vm = load(repo)
        vm.onAction(GroupsAction.Page(GroupsPage.MEMBERS, "g"))
        runCurrent()
        assertTrue(vm.state.value.canManage)
        val id = vm.state.value.members.last().id
        vm.onAction(GroupsAction.Role(id, true))
        runCurrent()
        assertNotNull(vm.state.value.confirmation)
        val barrier = CompletableDeferred<Unit>()
        repo.detailing = {
            barrier.await()
            ClientResult.Ready(groupDetail(GroupRole.MEMBER))
        }
        repo.invalidations.emit(ClientResult.Ready(Unit))
        runCurrent()
        assertNull(vm.state.value.confirmation)
        assertFalse(vm.state.value.canManage)
        barrier.complete(Unit)
        runCurrent()
        assertFalse(vm.state.value.canManage)
        vm.onAction(GroupsAction.Role(id, true))
        confirm(vm)
        assertTrue(repo.changes.isEmpty())
    }

    @Test fun wrongAccountFailedReadsAndCloseConcealDataRatherThanFakeEmptySuccess() = runTest(timeout = 5.seconds) {
        val barrier = CompletableDeferred<Unit>()
        val accounts = FakeGroupAccounts()
        val session = FakeGroupSession()
        val repo = FakeGroups().apply {
            listing = {
                barrier.await()
                ClientResult.Ready(listOf(groupDetail().group))
            }
        }
        val vm = load(repo, accounts, session)
        accounts.value = ClientResult.Ready(AccountCatalog(emptyList(), null))
        barrier.complete(Unit)
        runCurrent()
        assertTrue(vm.state.value.accountRequired)
        assertTrue(vm.state.value.groups.isEmpty())
        assertFalse(vm.state.value.loaded)
        session.background()
        runCurrent()
        assertTrue(vm.state.value.groups.isEmpty())
    }

    @Test fun failedSnapshotIsNotEmptyAndVisibilityCancelsLateResults() = runTest(timeout = 5.seconds) {
        val repo = FakeGroups().apply { listing = { ClientResult.Failed(ClientProblem(ClientFailureKind.STORAGE, 8, ClientOutcome.NONE)) } }
        val vm = load(repo)
        assertFalse(vm.state.value.loaded)
        assertNotNull(vm.state.value.problem)
        val barrier = CompletableDeferred<Unit>()
        repo.listing = {
            withContext(NonCancellable) { barrier.await() }
            ClientResult.Ready(listOf(groupDetail().group))
        }
        vm.onAction(GroupsAction.Refresh)
        runCurrent()
        vm.onAction(GroupsAction.Visible(false))
        barrier.complete(Unit)
        runCurrent()
        assertTrue(vm.state.value.groups.isEmpty())
    }

    @Test fun fiftyThousandMemberRosterStaysWindowedInBothDirections() = runTest(timeout = 30.seconds) {
        val own = GroupMember("self", "root", "own", GroupRole.OWNER, true)
        val roster = listOf(own) + List(49_999) { GroupMember("peer-$it", "peer-root-$it", "peer-device-$it", GroupRole.MEMBER, true) }
        val repo = FakeGroups().apply { rostering = { ClientResult.Ready(roster) } }
        val vm = load(repo)
        vm.onAction(GroupsAction.Page(GroupsPage.MEMBERS, "g"))
        runCurrent()
        assertEquals(100, vm.state.value.members.size)
        assertTrue(vm.state.value.paging(GroupList.MEMBERS).more)
        val started = System.nanoTime()
        var slowest = 0L
        repeat(499) {
            val before = System.nanoTime()
            vm.onAction(GroupsAction.More(GroupList.MEMBERS))
            runCurrent()
            slowest = maxOf(slowest, System.nanoTime() - before)
            assertTrue(vm.state.value.members.size <= 600)
        }
        val total = (System.nanoTime() - started) / 1_000_000
        println("group members 50k: 500 pages in $total ms, slowest page ${slowest / 1_000_000} ms, window ${vm.state.value.members.size}")
        assertEquals("peer-device-49998", vm.state.value.members.last().device)
        assertFalse(vm.state.value.paging(GroupList.MEMBERS).more)
        assertTrue(vm.state.value.paging(GroupList.MEMBERS).before)
        vm.onAction(GroupsAction.More(GroupList.MEMBERS, forward = false))
        runCurrent()
        assertTrue(vm.state.value.members.size <= 600)
        assertEquals("peer-device-49299", vm.state.value.members.first().device)
        // Only peers are manageable; the owner's own row never is.
        assertTrue(vm.state.value.members.all { it.manageable })
        vm.onAction(GroupsAction.Query("peer-4999"))
        advanceTimeBy(300)
        runCurrent()
        assertEquals(10, vm.state.value.members.size)
        assertEquals(null, repo.cursors.last().second)
    }

    @Test fun groupListHasNoRowCapAndPagesThroughCursors() = runTest(timeout = 10.seconds) {
        val rows = List(1_500) { GroupSummary("g$it", "Group $it", 1u, listOf("own")) }
        val repo = FakeGroups().apply { listing = { ClientResult.Ready(rows) } }
        val vm = load(repo)
        assertTrue(vm.state.value.loaded)
        assertNull(vm.state.value.problem)
        assertEquals(100, vm.state.value.groups.size)
        repeat(14) {
            vm.onAction(GroupsAction.More(GroupList.GROUPS))
            runCurrent()
        }
        assertEquals("g1499", vm.state.value.groups.last().id)
        assertTrue(vm.state.value.groups.size <= 600)
    }

    @Test fun memberPageChangesRoleAndRemovesAfterConfirmationThenReturnsToRoster() = runTest(timeout = 5.seconds) {
        val repo = FakeGroups()
        val vm = load(repo)
        vm.onAction(GroupsAction.Page(GroupsPage.MEMBERS, "g"))
        runCurrent()
        val own = vm.state.value.members.first()
        vm.onAction(GroupsAction.Page(GroupsPage.MEMBER, own.id))
        runCurrent()
        assertFalse(vm.state.value.selectedMember!!.manageable)
        vm.onAction(GroupsAction.Remove(own.id))
        runCurrent()
        assertNull(vm.state.value.confirmation)
        vm.onAction(GroupsAction.Back)
        runCurrent()
        val peer = vm.state.value.members.last()
        vm.onAction(GroupsAction.Page(GroupsPage.MEMBER, peer.id))
        runCurrent()
        assertEquals(GroupsPage.MEMBER, vm.state.value.page)
        assertTrue(vm.state.value.selectedMember!!.manageable)
        vm.onAction(GroupsAction.Role(peer.id, true))
        confirm(vm)
        assertEquals(GroupOperation.ROLE to GroupRole.ADMIN, repo.changes.last().second.let { it.operation to it.role })
        vm.onAction(GroupsAction.Remove(peer.id))
        runCurrent()
        assertNotNull(vm.state.value.confirmation)
        confirm(vm)
        assertEquals(GroupOperation.REMOVE, repo.changes.last().second.operation)
        assertEquals("peer", repo.changes.last().second.member?.device)
        assertEquals(GroupsPage.MEMBERS, vm.state.value.page)
    }

    @Test fun transferExplainsWhyItIsUnavailableWithoutAnyChange() = runTest(timeout = 5.seconds) {
        val repo = FakeGroups()
        val vm = load(repo)
        vm.onAction(GroupsAction.Page(GroupsPage.DETAIL, "g"))
        runCurrent()
        vm.onAction(GroupsAction.Unavailable(GroupControl.TRANSFER))
        runCurrent()
        assertNotNull(vm.state.value.notice)
        assertNull(vm.state.value.confirmation)
        assertTrue(repo.changes.isEmpty())
    }

    @Test fun invitePickerReadsAcceptedContactPagesAndAddsTheRootQualifiedContact() = runTest(timeout = 5.seconds) {
        val repo = FakeGroups()
        val people = FakeGroupContacts().apply {
            this.people = listOf(
                ContactSummary("link", "peer-new", "New peer", true, "new-root"),
                ContactSummary("rootless", "x", "No root", false)
            )
        }
        val vm = load(repo, people = people)
        vm.onAction(GroupsAction.Page(GroupsPage.MEMBERS, "g"))
        runCurrent()
        vm.onAction(GroupsAction.Page(GroupsPage.INVITE, "g"))
        runCurrent()
        assertEquals(listOf(ContactListScope.ACCEPTED), people.scopes)
        assertEquals(listOf("link"), vm.state.value.contacts.map { it.id })
        vm.onAction(GroupsAction.Add("link"))
        confirm(vm)
        val change = repo.changes.single().second
        assertEquals(GroupOperation.ADD to "new-root", change.operation to change.root)
    }

    @Test fun enteringAtGroupDetailsReturnsToTheCallerOnBackButMembersStillBackToDetails() = runTest(timeout = 5.seconds) {
        val repo = FakeGroups()
        val vm = load(repo)
        val events = mutableListOf<GroupsEvent>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.events.collect { events.add(it) } }
        vm.onAction(GroupsAction.Enter("elsewhere"))
        runCurrent()
        assertEquals(GroupsPage.DETAIL, vm.state.value.page)
        assertEquals("elsewhere", vm.state.value.selected)
        vm.onAction(GroupsAction.Page(GroupsPage.MEMBERS, "elsewhere"))
        runCurrent()
        vm.onAction(GroupsAction.Back)
        runCurrent()
        assertEquals(GroupsPage.DETAIL, vm.state.value.page)
        assertTrue(events.isEmpty())
        vm.onAction(GroupsAction.Back)
        runCurrent()
        assertEquals(listOf(GroupsEvent.Back), events)
    }

    // ---- MLS group screens: nothing survives a lock, the create form across accounts, a screen opened while its
    // account is purged, and no stale Back for a screen that is not shown.

    private class MlsRepo : MlsGroupRepository by UnavailableMlsGroups {
        var lists = 0
        var infos = 0
        override suspend fun list(account: String, cursor: String?): ClientResult<MlsGroupPage<MlsGroup>> {
            lists += 1
            return ClientResult.Ready(MlsGroupPage(emptyList(), null))
        }
        override suspend fun info(account: String, groupId: String): ClientResult<MlsGroup> {
            infos += 1
            return UnavailableMlsGroups.info(account, groupId)
        }
    }

    private fun <T> TestScope.taking(flow: Flow<T>): MutableList<T> {
        val got = mutableListOf<T>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { flow.collect { got += it } }
        return got
    }

    @Test fun mlsGroupsDropTheJoinSheetAndTypedLinkOnLockAndReadTheListAgainAfterTheUnlock() = runTest(timeout = 5.seconds) {
        val repo = MlsRepo()
        val session = MlsGroupSession(repo, backgroundScope)
        val vm = MlsGroupsViewModel(session)
        taking(vm.state)
        taking(vm.events)
        vm.onAction(MlsGroupsAction.Open("a"))
        vm.onAction(MlsGroupsAction.OpenJoin)
        vm.onAction(MlsGroupsAction.Link("rfinv-typed"))
        runCurrent()
        assertEquals("rfinv-typed", vm.state.value.join?.link)
        val reads = repo.lists
        session.appLocked("a")
        runCurrent()
        assertNull(vm.state.value.join)
        assertEquals("nothing is read while the account is purged", reads, repo.lists)
        session.appUnlocked()
        runCurrent()
        assertEquals("the list on screen reads again once admitted", reads + 1, repo.lists)
        assertNull(vm.state.value.join)
    }

    @Test fun mlsCreateKeepsNoFormAcrossAnAccountChangeAndClosesOnLock() = runTest(timeout = 5.seconds) {
        val session = MlsGroupSession(MlsRepo(), backgroundScope)
        val vm = MlsCreateViewModel(session)
        taking(vm.state)
        val events = taking(vm.events)
        vm.onAction(MlsCreateAction.Open("a"))
        vm.onAction(MlsCreateAction.Name("Team A"))
        vm.onAction(MlsCreateAction.Approval(false))
        runCurrent()
        assertEquals("Team A", vm.state.value.name)
        vm.onAction(MlsCreateAction.Open("b"))
        runCurrent()
        assertEquals("", vm.state.value.name)
        assertTrue(vm.state.value.approval)
        vm.onAction(MlsCreateAction.Name("Team B"))
        runCurrent()
        session.appLocked("b")
        runCurrent()
        assertEquals("", vm.state.value.name)
        assertEquals(listOf(MlsCreateEvent.Back), events)
    }

    @Test fun mlsInfoDropsTheLeaveConfirmationOnLockAndCloses() = runTest(timeout = 5.seconds) {
        val session = MlsGroupSession(MlsRepo(), backgroundScope)
        val vm = MlsInfoViewModel(session)
        taking(vm.state)
        val events = taking(vm.events)
        vm.onAction(MlsInfoAction.Open("a", "g"))
        vm.onAction(MlsInfoAction.AskLeave)
        runCurrent()
        assertTrue(vm.state.value.confirmLeave)
        session.appLocked("a")
        runCurrent()
        assertFalse(vm.state.value.confirmLeave)
        assertEquals(listOf(MlsInfoEvent.Back), events)
    }

    @Test fun mlsSettingsDropTheTypedNameOnLockAndClose() = runTest(timeout = 5.seconds) {
        val session = MlsGroupSession(MlsRepo(), backgroundScope)
        val vm = MlsSettingsViewModel(session)
        val events = taking(vm.events)
        vm.onAction(MlsSettingsAction.Open("a", "g"))
        vm.onAction(MlsSettingsAction.Draft("Typed name"))
        runCurrent()
        assertEquals("Typed name", vm.state.value.draft)
        session.appLocked("a")
        runCurrent()
        assertEquals(MlsSettingsUi(), vm.state.value)
        assertEquals(listOf(MlsSettingsEvent.Back), events)
    }

    @Test fun mlsMembersDropTheSearchAndMenuOnLockAndClose() = runTest(timeout = 5.seconds) {
        val session = MlsGroupSession(MlsRepo(), backgroundScope)
        val vm = MlsMembersViewModel(session)
        val events = taking(vm.events)
        vm.onAction(MlsMembersAction.Open("a", "g"))
        vm.onAction(MlsMembersAction.Search("ana"))
        vm.onAction(MlsMembersAction.OpenMenu("anchor-1"))
        runCurrent()
        assertEquals("ana", vm.state.value.query)
        session.appLocked("a")
        runCurrent()
        assertEquals(MlsMembersUi(), vm.state.value)
        assertEquals(listOf(MlsMembersEvent.Back), events)
    }

    @Test fun mlsRequestsCloseOnLock() = runTest(timeout = 5.seconds) {
        val session = MlsGroupSession(MlsRepo(), backgroundScope)
        val vm = MlsRequestsViewModel(session)
        val events = taking(vm.events)
        vm.onAction(MlsRequestsAction.Open("a", "g"))
        runCurrent()
        session.appLocked("a")
        runCurrent()
        assertEquals(listOf(MlsRequestsEvent.Back), events)
    }

    @Test fun mlsInviteDropsTheRevokeConfirmationOnLockAndCloses() = runTest(timeout = 5.seconds) {
        val session = MlsGroupSession(MlsRepo(), backgroundScope)
        val vm = MlsInviteViewModel(session, InMemoryMlsGroupNotices())
        val events = taking(vm.events)
        vm.onAction(MlsInviteAction.Open("a", "g", fromCreate = false))
        vm.onAction(MlsInviteAction.AskRevoke("inv-1"))
        runCurrent()
        assertEquals("inv-1", vm.state.value.confirmRevoke)
        session.appLocked("a")
        runCurrent()
        assertNull(vm.state.value.confirmRevoke)
        assertNull(vm.state.value.link)
        assertEquals(listOf(MlsInviteEvent.Back), events)
    }

    @Test fun anMlsScreenNotShownAtTheLockIsNotClosedWhenOpenedAgainAfterTheUnlock() = runTest(timeout = 5.seconds) {
        val repo = MlsRepo()
        val session = MlsGroupSession(repo, backgroundScope)
        val vm = MlsInfoViewModel(session)
        vm.onAction(MlsInfoAction.Open("a", "g"))
        vm.onAction(MlsInfoAction.AskLeave)
        runCurrent()
        session.appLocked("a")
        runCurrent()
        session.appUnlocked()
        runCurrent()
        // The screen comes back: no Back is waiting for it, and it reads the group again.
        val events = taking(vm.events)
        val reads = repo.infos
        vm.onAction(MlsInfoAction.Open("a", "g"))
        runCurrent()
        assertEquals(emptyList<MlsInfoEvent>(), events)
        assertEquals(reads + 1, repo.infos)
        assertFalse(vm.state.value.confirmLeave)
    }

    @Test fun anMlsScreenOpenedWhileItsAccountIsPurgedClosesOnceTheAccountIsAdmitted() = runTest(timeout = 5.seconds) {
        val session = MlsGroupSession(MlsRepo(), backgroundScope)
        session.appLocked("a")
        val vm = MlsInfoViewModel(session)
        val events = taking(vm.events)
        vm.onAction(MlsInfoAction.Open("a", "g"))
        runCurrent()
        assertEquals(emptyList<MlsInfoEvent>(), events)
        session.appUnlocked()
        runCurrent()
        assertEquals(listOf(MlsInfoEvent.Back), events)
    }

    // ---- MLS screens: removed or banned, completed member actions, paced rows, owner leave, unavailable settings -------

    /** An owner of one group with a roster of two, whose admin calls answer as scripted; events go through [bus]. */
    private class AdminRepo(
        val role: MlsGroupRole = MlsGroupRole.OWNER,
        override val ownerTransfer: Boolean = false,
        val approve: ClientResult<MlsGroupCommit> = ClientResult.Ready(MlsGroupCommit(10))
    ) : MlsGroupRepository by UnavailableMlsGroups {
        val bus = MutableSharedFlow<MlsGroupSignal>(extraBufferCapacity = 16)
        var leaves = 0
        var infoReads = 0
        var memberReads = 0
        var removes = 0
        var approves = 0
        var inviteReads = 0
        var myRole = role
        var notMember = false

        /** When set, the info read answers with this failure (a transport error, an unavailable version). */
        var infoFailure: ClientResult<MlsGroup>? = null
        var infoGate: CompletableDeferred<Unit>? = null
        var requestExpiry: Long? = null
        var remove: ClientResult<MlsGroupCommit> = ClientResult.Ready(MlsGroupCommit(10))
        var name: ClientResult<MlsGroupCommit> = ClientResult.Ready(MlsGroupCommit(11))
        override suspend fun info(account: String, groupId: String): ClientResult<MlsGroup> {
            infoReads += 1
            infoGate?.let { g ->
                infoGate = null
                g.await()
            }
            if (notMember) {
                return ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.REFUSED, statusName = "not_member"))
            }
            infoFailure?.let { return it }
            return ClientResult.Ready(
                MlsGroup(
                    groupId, "Design", 2, 0, true, myRole, "node.example", true, MlsGroupPush.ALL, MlsGroupCatchUp.IDLE, 0, 0, false, null,
                    null, null, 9, null, 0, 0, 0, null, warnings = listOf(MlsGroupWarning.HostUnusual(MlsGroupHostUnusual.LATE_ROLL))
                )
            )
        }
        override suspend fun invites(account: String, groupId: String): ClientResult<List<MlsGroupInvite>> {
            inviteReads += 1
            return ClientResult.Ready(emptyList())
        }
        override suspend fun join(account: String, link: String): ClientResult<MlsGroupJoin> = ClientResult.Ready(MlsGroupJoin.Joined("g"))
        override suspend fun pendingJoins(account: String): ClientResult<List<MlsGroupPending>> = ClientResult.Ready(emptyList())
        override suspend fun members(account: String, groupId: String, cursor: String?): ClientResult<MlsGroupPage<MlsGroupMember>> {
            memberReads += 1
            return ClientResult.Ready(
                MlsGroupPage(
                    listOf(
                        MlsGroupMember("a-me", "Sam", myRole, false, 1, true),
                        MlsGroupMember("a-dana", "Dana", MlsGroupRole.MEMBER, false, 1, false)
                    ),
                    null
                )
            )
        }
        override suspend fun removeMember(account: String, groupId: String, anchor: String): ClientResult<MlsGroupCommit> {
            removes += 1
            return remove
        }
        override suspend fun requests(
            account: String,
            groupId: String,
            cursor: String?,
            limit: Int
        ): ClientResult<MlsGroupPage<MlsJoinRequest>> =
            ClientResult.Ready(MlsGroupPage(listOf(MlsJoinRequest("rq-1", "a-req", "Dana", false, 1L, requestExpiry)), null))
        override suspend fun approveRequest(account: String, groupId: String, requestId: String): ClientResult<MlsGroupCommit> {
            approves += 1
            return approve
        }
        override suspend fun setName(account: String, groupId: String, name: String) = this.name
        override suspend fun leave(account: String, groupId: String): ClientResult<Unit> {
            leaves += 1
            return ClientResult.Ready(Unit)
        }
        override fun events(account: String): Flow<MlsGroupSignal> = bus
    }

    private fun unreachable(): ClientResult<MlsGroup> =
        ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.REFUSED, statusName = "host_unreachable"))

    private fun membership(seq: Long, change: MlsGroupChangeKind, anchor: String, me: Boolean = false, role: MlsGroupRole? = null) =
        MlsGroupSignal.Service(
            "g",
            MlsGroupPost(
                seq, "p$seq", null, 1L, MlsGroupPostKind.MEMBERSHIP, null, null, emptyList(), MlsGroupPostState.Sent(seq),
                listOf(MlsGroupChange(change, anchor, null, false, role, me)), null, null, null
            )
        )

    @Test fun mlsMembersConfirmACompletedRemovalAndShowTheNoticeWhenThisAccountIsRemoved() = runTest(timeout = 5.seconds) {
        val repo = AdminRepo()
        val session = MlsGroupSession(repo, backgroundScope)
        val vm = MlsMembersViewModel(session)
        taking(vm.state)
        vm.onAction(MlsMembersAction.Open("a", "g"))
        runCurrent()
        vm.onAction(MlsMembersAction.OpenMenu("a-dana"))
        vm.onAction(MlsMembersAction.Choose(MlsMemberActionKind.REMOVE))
        runCurrent()
        vm.onAction(MlsMembersAction.Confirm)
        runCurrent()
        assertNull("no line while the removal waits for its event", vm.state.value.done)
        repo.bus.emit(membership(10, MlsGroupChangeKind.REMOVED, "a-dana"))
        runCurrent()
        assertEquals(MlsMemberDoneUi(MlsMemberActionKind.REMOVE, "Dana"), vm.state.value.done)
        vm.onAction(MlsMembersAction.DismissDone)
        runCurrent()
        assertNull(vm.state.value.done)
        // Removed from the group: the notice shows and no row offers an action.
        repo.bus.emit(membership(12, MlsGroupChangeKind.REMOVED, "a-me", me = true))
        runCurrent()
        assertEquals(MlsReadOnly.REMOVED, vm.state.value.removal)
        assertTrue(vm.state.value.rows.all { it.actions.isEmpty() })
    }

    private fun refusal(code: String): ClientResult<MlsGroupCommit> =
        ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.NONE, statusName = code))

    private fun TestScope.removingDana(repo: AdminRepo): MlsMembersViewModel {
        val vm = MlsMembersViewModel(MlsGroupSession(repo, backgroundScope))
        taking(vm.state)
        vm.onAction(MlsMembersAction.Open("a", "g"))
        runCurrent()
        vm.onAction(MlsMembersAction.OpenMenu("a-dana"))
        vm.onAction(MlsMembersAction.Choose(MlsMemberActionKind.REMOVE))
        runCurrent()
        vm.onAction(MlsMembersAction.Confirm)
        runCurrent()
        return vm
    }

    @Test fun mlsMembersShowNoCompletionLineWhenThisAccountIsRemovedDuringTheAction() = runTest(timeout = 5.seconds) {
        val repo = AdminRepo()
        val vm = removingDana(repo)
        // Dana removes this account first; the removal of Dana is never applied.
        repo.bus.emit(membership(10, MlsGroupChangeKind.REMOVED, "a-me", me = true))
        runCurrent()
        assertEquals(MlsReadOnly.REMOVED, vm.state.value.removal)
        assertNull("no line for a removal that did not happen", vm.state.value.done)
        assertTrue("no rows are listed", vm.state.value.rows.isEmpty())
    }

    @Test fun mlsMembersShowTheRefusalOfAnActionAndNoCompletionLine() = runTest(timeout = 5.seconds) {
        val repo = AdminRepo().apply { remove = refusal("owner_protected") }
        val vm = removingDana(repo)
        assertEquals("owner_protected", vm.state.value.actionFailure?.code)
        assertNull(vm.state.value.done)
    }

    @Test fun mlsMembersReadTheListAgainWhenTheRoleMovedElsewhere() = runTest(timeout = 5.seconds) {
        val repo = AdminRepo().apply { remove = refusal("not_admin") }
        val vm = MlsMembersViewModel(MlsGroupSession(repo, backgroundScope))
        taking(vm.state)
        vm.onAction(MlsMembersAction.Open("a", "g"))
        runCurrent()
        assertEquals(MlsGroupRole.OWNER, vm.state.value.rows.first { it.me }.role)
        vm.onAction(MlsMembersAction.OpenMenu("a-dana"))
        vm.onAction(MlsMembersAction.Choose(MlsMemberActionKind.REMOVE))
        runCurrent()
        // The owner was made a plain member on another device; the server refuses the removal.
        repo.myRole = MlsGroupRole.MEMBER
        vm.onAction(MlsMembersAction.Confirm)
        runCurrent()
        assertEquals("not_admin", vm.state.value.actionFailure?.code)
        assertEquals("this account left the old section", MlsGroupRole.MEMBER, vm.state.value.rows.first { it.me }.role)
        assertEquals(2, repo.memberReads)
    }

    @Test fun aRemovedMemberAsksForNoMemberOrInfoReadAndHasNoMembersEntry() = runTest(timeout = 5.seconds) {
        val repo = AdminRepo()
        val session = MlsGroupSession(repo, backgroundScope)
        val info = MlsInfoViewModel(session)
        taking(info.state)
        val events = taking(info.events)
        info.onAction(MlsInfoAction.Open("a", "g"))
        runCurrent()
        repo.bus.emit(membership(12, MlsGroupChangeKind.REMOVED, "a-me", me = true))
        runCurrent()
        assertEquals(MlsReadOnly.REMOVED, info.state.value.removal)
        val reads = repo.infoReads to repo.memberReads
        info.onAction(MlsInfoAction.Refresh)
        info.onAction(MlsInfoAction.Members)
        runCurrent()
        assertTrue("no Members entry opens", events.none { it is MlsInfoEvent.Members })
        val members = MlsMembersViewModel(session)
        taking(members.state)
        members.onAction(MlsMembersAction.Open("a", "g"))
        members.onAction(MlsMembersAction.Search("da"))
        members.onAction(MlsMembersAction.LoadMore)
        runCurrent()
        assertEquals("nothing is read for a group this account is no longer in", reads, repo.infoReads to repo.memberReads)
        assertEquals("the notice stays", MlsReadOnly.REMOVED, members.state.value.removal)
    }

    @Test fun mlsInfoOffersNoLeaveToABannedMemberAndTheOwnerLeaveTextFollowsTheCore() = runTest(timeout = 5.seconds) {
        val repo = AdminRepo(ownerTransfer = true)
        val session = MlsGroupSession(repo, backgroundScope)
        val vm = MlsInfoViewModel(session)
        taking(vm.state)
        vm.onAction(MlsInfoAction.Open("a", "g"))
        runCurrent()
        assertTrue(vm.state.value.ownerTransfer)
        assertNull(vm.state.value.removal)
        repo.bus.emit(membership(12, MlsGroupChangeKind.BANNED, "a-me", me = true))
        runCurrent()
        assertEquals(MlsReadOnly.BANNED, vm.state.value.removal)
        vm.onAction(MlsInfoAction.AskLeave)
        vm.onAction(MlsInfoAction.ConfirmLeave)
        runCurrent()
        assertEquals("a banned member has nothing to leave", 0, repo.leaves)
        assertFalse(MlsInfoViewModel(MlsGroupSession(AdminRepo(), backgroundScope)).state.value.ownerTransfer)
    }

    @Test fun mlsRequestRowsDropAPacedRefusalOnceItsWaitIsOver() = runTest(timeout = 5.seconds) {
        fun paced(at: Long) =
            ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.NONE, statusName = "paced", detail = at))
        for ((until, shown) in listOf(System.currentTimeMillis() + 600_000L to true, System.currentTimeMillis() - 1_000L to false)) {
            val session = MlsGroupSession(AdminRepo(approve = paced(until)), backgroundScope)
            val vm = MlsRequestsViewModel(session)
            taking(vm.state)
            vm.onAction(MlsRequestsAction.Open("a", "g"))
            runCurrent()
            vm.onAction(MlsRequestsAction.AskApprove("rq-1"))
            vm.onAction(MlsRequestsAction.Confirm)
            runCurrent()
            assertEquals("paced until $until", shown, vm.state.value.rows.single().failure?.code == "paced")
            assertEquals(shown, vm.state.value.paced)
        }
    }

    @Test fun mlsSettingsDisableTheirControlsWhenGroupsAreUnavailable() = runTest(timeout = 5.seconds) {
        val repo = AdminRepo().apply { name = ClientResult.Unavailable(ClientFeature.GROUPS) }
        val session = MlsGroupSession(repo, backgroundScope)
        val vm = MlsSettingsViewModel(session)
        taking(vm.state)
        vm.onAction(MlsSettingsAction.Open("a", "g"))
        runCurrent()
        assertTrue(vm.state.value.canEdit)
        vm.onAction(MlsSettingsAction.Draft("Design team"))
        runCurrent()
        vm.onAction(MlsSettingsAction.Save)
        runCurrent()
        assertEquals(true, vm.state.value.failure?.unavailable)
        assertFalse(vm.state.value.canEdit)
        assertFalse(vm.state.value.canSave)
    }

    // ---- MLS screens: the action id from Confirm to the outcome, the bound, the roster after an exit, re-entry --------------

    private fun TestScope.membersOf(session: MlsGroupSession): MlsMembersViewModel {
        val vm = MlsMembersViewModel(session)
        taking(vm.state)
        vm.onAction(MlsMembersAction.Open("a", "g"))
        runCurrent()
        return vm
    }

    @Test fun confirmReChecksWhatTheMenuChecked() = runTest(timeout = 5.seconds) {
        val repo = AdminRepo(role = MlsGroupRole.ADMIN)
        val session = MlsGroupSession(repo, backgroundScope)
        val vm = membersOf(session)
        vm.onAction(MlsMembersAction.OpenMenu("a-dana"))
        vm.onAction(MlsMembersAction.Choose(MlsMemberActionKind.REMOVE))
        runCurrent()
        assertNotNull(vm.state.value.confirm)
        // The owner makes Dana an admin while the confirmation is open: an admin may not remove an admin any more.
        repo.bus.emit(membership(9, MlsGroupChangeKind.ROLE_CHANGED, "a-dana", role = MlsGroupRole.ADMIN))
        runCurrent()
        vm.onAction(MlsMembersAction.Confirm)
        runCurrent()
        assertEquals("nothing is called", 0, repo.removes)
        assertNull("the session was not asked either: no wait started", session.admin("a", "g").first().outcome)
        assertNull(vm.state.value.confirm)
        // Someone else removes Dana later: that is not this user's change.
        repo.bus.emit(membership(10, MlsGroupChangeKind.REMOVED, "a-dana"))
        runCurrent()
        assertNull(vm.state.value.done)
    }

    @Test fun noLineForAChangeSomeoneElseMade() = runTest(timeout = 5.seconds) {
        val repo = AdminRepo().apply { remove = refusal("owner_protected") }
        val vm = removingDana(repo)
        assertEquals("owner_protected", vm.state.value.actionFailure?.code)
        repo.bus.emit(membership(11, MlsGroupChangeKind.REMOVED, "a-dana"))
        runCurrent()
        assertFalse(vm.state.value.rows.any { it.anchor == "a-dana" })
        assertNull("another admin's removal is not this user's", vm.state.value.done)
    }

    @Test fun aLineOnlyOnceTheListShowsTheChange() = runTest(timeout = 5.seconds) {
        // The commit at the reply's position applies, but its row shows no change for Dana: the wait ends with no line, and
        // Dana's removal afterwards is someone else's change.
        val repo = AdminRepo()
        val vm = removingDana(repo)
        repo.bus.emit(membership(10, MlsGroupChangeKind.JOINED, "a-new"))
        runCurrent()
        assertTrue(vm.state.value.rows.any { it.anchor == "a-dana" })
        assertNull(vm.state.value.done)
        repo.bus.emit(membership(11, MlsGroupChangeKind.REMOVED, "a-dana"))
        runCurrent()
        assertNull(vm.state.value.done)
        // The normal path: the line comes in the same state as the row leaving.
        val other = AdminRepo()
        val seen = mutableListOf<MlsMembersUi>()
        val vm2 = removingDana(other)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm2.state.collect { seen += it } }
        other.bus.emit(membership(10, MlsGroupChangeKind.REMOVED, "a-dana"))
        runCurrent()
        val first = seen.first { it.done != null }
        assertEquals(MlsMemberDoneUi(MlsMemberActionKind.REMOVE, "Dana"), first.done)
        assertFalse("the row left in the same frame", first.rows.any { it.anchor == "a-dana" })
        val gapless = seen.none { it.done == null && it.rows.none { r -> r.anchor == "a-dana" } && it.loaded }
        assertTrue("no frame shows the row gone without the line", gapless)
    }

    @Test fun anExpiredWaitShowsTheSentNoticeAndNoBusyRow() = runTest(timeout = 5.seconds) {
        val repo = AdminRepo()
        val vm = removingDana(repo)
        assertTrue(vm.state.value.rows.first { it.anchor == "a-dana" }.updating)
        advanceTimeBy(MlsAdminRules.PENDING_BOUND_MS + 1)
        runCurrent()
        val state = vm.state.value
        assertEquals("the notice names the person", MlsMemberSentUi("a-dana", "Dana"), state.pendingExpired)
        assertTrue(state.rows.none { it.updating })
        assertFalse(state.busy)
        assertNull(state.done)
        // The menu of the same person keeps the explanation; another person's menu clears it.
        vm.onAction(MlsMembersAction.OpenMenu("a-dana"))
        runCurrent()
        assertEquals(MlsMemberSentUi("a-dana", "Dana"), vm.state.value.pendingExpired)
        vm.onAction(MlsMembersAction.CloseMenu)
        vm.onAction(MlsMembersAction.OpenMenu("a-me"))
        runCurrent()
        assertNull(vm.state.value.pendingExpired)
    }

    @Test fun refreshOnTheSentNoticeSendsOneMemberRead() = runTest(timeout = 5.seconds) {
        val repo = AdminRepo()
        val vm = removingDana(repo)
        advanceTimeBy(MlsAdminRules.PENDING_BOUND_MS + 1)
        runCurrent()
        assertNotNull(vm.state.value.pendingExpired)
        val reads = repo.memberReads
        val infos = repo.infoReads
        advanceTimeBy(60_000)
        runCurrent()
        assertEquals("no read before the tap", reads, repo.memberReads)
        vm.onAction(MlsMembersAction.RefreshSent)
        vm.onAction(MlsMembersAction.RefreshSent)
        runCurrent()
        assertEquals("one read of the member list", reads + 1, repo.memberReads)
        assertEquals("and nothing else", infos, repo.infoReads)
        assertNull("the notice goes with the tap", vm.state.value.pendingExpired)
        assertEquals(2, vm.state.value.rows.size)
        vm.onAction(MlsMembersAction.RefreshSent)
        runCurrent()
        assertEquals("without the notice the action does nothing", reads + 1, repo.memberReads)
    }

    @Test fun aFailedMembershipCheckShowsTheFailureRowAndTryAgainReadsTheFirstPage() = runTest(timeout = 5.seconds) {
        // The check is out while the screen opens (a real call suspends), then fails with a transport error.
        val first = CompletableDeferred<Unit>()
        val repo = AdminRepo().apply {
            infoFailure = unreachable()
            infoGate = first
        }
        val vm = membersOf(MlsGroupSession(repo, backgroundScope))
        first.complete(Unit)
        advanceTimeBy(120_000)
        runCurrent()
        val failed = vm.state.value
        assertEquals("host_unreachable", failed.failure?.code)
        assertFalse(failed.loading)
        assertFalse(failed.loaded)
        assertNull(failed.removal)
        assertEquals(1 to 0, repo.infoReads to repo.memberReads)
        // "Try again" starts exactly one new membership check; once it answers, the queued member read goes out once.
        repo.infoFailure = null
        val gate = CompletableDeferred<Unit>()
        repo.infoGate = gate
        vm.onAction(MlsMembersAction.Retry)
        vm.onAction(MlsMembersAction.Retry)
        runCurrent()
        assertEquals(2 to 0, repo.infoReads to repo.memberReads)
        assertTrue("the loading row while the check runs", vm.state.value.loading)
        assertNull(vm.state.value.failure)
        gate.complete(Unit)
        runCurrent()
        assertEquals(2 to 1, repo.infoReads to repo.memberReads)
        assertTrue(vm.state.value.loaded)
        assertEquals(2, vm.state.value.rows.size)
    }

    @Test fun aFailedMembershipCheckShowsAFailureOnTheInviteScreenNotAnEmptyList() = runTest(timeout = 5.seconds) {
        val first = CompletableDeferred<Unit>()
        val repo = AdminRepo().apply {
            infoFailure = unreachable()
            infoGate = first
        }
        val vm = MlsInviteViewModel(MlsGroupSession(repo, backgroundScope), InMemoryMlsGroupNotices())
        taking(vm.state)
        vm.onAction(MlsInviteAction.Open("a", "g", fromCreate = false))
        runCurrent()
        assertTrue("the list is loading while the check runs", vm.state.value.loading)
        first.complete(Unit)
        runCurrent()
        assertEquals(1, repo.infoReads)
        val failed = vm.state.value
        assertEquals("host_unreachable", failed.listFailure?.code)
        assertNull("not the line under New link", failed.failure)
        assertFalse(failed.loading)
        assertEquals(0, repo.inviteReads)
        repo.infoFailure = null
        vm.onAction(MlsInviteAction.Retry)
        runCurrent()
        assertEquals(2, repo.infoReads)
        assertEquals(1, repo.inviteReads)
        assertNull(vm.state.value.listFailure)
    }

    @Test fun anOwnRemovalEmptiesTheRosterOnAnOpenMembersScreen() = runTest(timeout = 5.seconds) {
        val repo = AdminRepo()
        val vm = membersOf(MlsGroupSession(repo, backgroundScope))
        assertEquals(2, vm.state.value.rows.size)
        repo.bus.emit(membership(12, MlsGroupChangeKind.REMOVED, "a-me", me = true))
        runCurrent()
        assertTrue(vm.state.value.rows.isEmpty())
        assertEquals(MlsReadOnly.REMOVED, vm.state.value.removal)
    }

    @Test fun aReEntryWhileTheMembersScreenIsOpenReadsTheListAgain() = runTest(timeout = 5.seconds) {
        val repo = AdminRepo()
        val session = MlsGroupSession(repo, backgroundScope)
        val vm = membersOf(session)
        repo.bus.emit(membership(12, MlsGroupChangeKind.REMOVED, "a-me", me = true))
        runCurrent()
        assertTrue(vm.state.value.rows.isEmpty())
        val reads = repo.memberReads
        session.submitJoin("a", "rfinv-again")
        runCurrent()
        assertEquals(reads + 1, repo.memberReads)
        assertEquals(2, vm.state.value.rows.size)
        assertNull(vm.state.value.removal)
    }

    @Test fun aMembersScreenRestoredAfterAClearForAGroupThisAccountLeftSendsNoMemberRead() = runTest(timeout = 5.seconds) {
        val gate = CompletableDeferred<Unit>()
        val repo = AdminRepo().apply {
            notMember = true
            infoGate = gate
        }
        val vm = membersOf(MlsGroupSession(repo, backgroundScope))
        vm.onAction(MlsMembersAction.Search("da"))
        vm.onAction(MlsMembersAction.LoadMore)
        runCurrent()
        assertTrue("the loading row shows while the info read is out", vm.state.value.loading)
        assertEquals("one info read and the member read waits for it", 1 to 0, repo.infoReads to repo.memberReads)
        gate.complete(Unit)
        runCurrent()
        assertEquals(0, repo.memberReads)
        assertEquals(1, repo.infoReads)
        assertEquals(MlsReadOnly.NOT_MEMBER, vm.state.value.removal)
        assertTrue(vm.state.value.rows.isEmpty())
    }

    @Test fun anInviteScreenRestoredForANonMemberSendsNoInviteList() = runTest(timeout = 5.seconds) {
        val gate = CompletableDeferred<Unit>()
        val repo = AdminRepo().apply {
            notMember = true
            infoGate = gate
        }
        val vm = MlsInviteViewModel(MlsGroupSession(repo, backgroundScope), InMemoryMlsGroupNotices())
        taking(vm.state)
        vm.onAction(MlsInviteAction.Open("a", "g", fromCreate = false))
        runCurrent()
        assertEquals("the invite list waits for the info read", 0, repo.inviteReads)
        gate.complete(Unit)
        runCurrent()
        assertEquals(0, repo.inviteReads)
        assertEquals(1, repo.infoReads)
    }

    @Test fun aRemovedMembersInfoShowsTheNameAndTheNoticeOnly() = runTest(timeout = 5.seconds) {
        val repo = AdminRepo()
        val vm = MlsInfoViewModel(MlsGroupSession(repo, backgroundScope))
        taking(vm.state)
        vm.onAction(MlsInfoAction.Open("a", "g"))
        runCurrent()
        val before = vm.state.value
        assertTrue(before.members > 0 && before.hostIpVisible && before.admin.warnings.isNotEmpty() && before.admin.settingsEntry)
        repo.bus.emit(membership(12, MlsGroupChangeKind.REMOVED, "a-me", me = true))
        runCurrent()
        val state = vm.state.value
        assertEquals("Design", state.name)
        assertEquals(MlsReadOnly.REMOVED, state.removal)
        assertEquals(0L, state.members)
        assertEquals(0L, state.agents)
        assertFalse(state.approval)
        assertFalse(state.hostIpVisible)
        assertNull(state.hostNode)
        assertNull(state.failure)
        assertEquals(MlsInfoAdminUi(), state.admin)
        assertTrue("no invite entry", state.readOnly)
    }

    @Test fun requestsConfirmReChecksTheRow() = runTest(timeout = 5.seconds) {
        var now = 1_000L
        val repo = AdminRepo().apply { requestExpiry = 5_000L }
        // The session's clock still sees the request as open: only the screen's check at the tap can stop the call.
        val vm = MlsRequestsViewModel(MlsGroupSession(repo, backgroundScope, clock = { 1_000L }), clock = { now })
        taking(vm.state)
        vm.onAction(MlsRequestsAction.Open("a", "g"))
        runCurrent()
        vm.onAction(MlsRequestsAction.AskApprove("rq-1"))
        runCurrent()
        assertNotNull(vm.state.value.confirm)
        // The request expires while the confirmation is open.
        now = 6_000L
        vm.onAction(MlsRequestsAction.Confirm)
        runCurrent()
        assertEquals(0, repo.approves)
    }
}
