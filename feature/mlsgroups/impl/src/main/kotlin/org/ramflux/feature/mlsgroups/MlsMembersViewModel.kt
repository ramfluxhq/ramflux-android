// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.mlsgroups

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import org.ramflux.data.AgentDirectoryRepository
import org.ramflux.data.ClientResult
import org.ramflux.data.ContactCommand
import org.ramflux.data.ContactDirectoryRepository
import org.ramflux.data.ContactOperation
import org.ramflux.data.MlsAdminKind
import org.ramflux.data.MlsAdminResult
import org.ramflux.data.MlsAdminRules
import org.ramflux.data.MlsGroupRole
import org.ramflux.data.MlsGroupSession
import org.ramflux.data.MlsScreenEvents
import org.ramflux.data.UnavailableAgentDirectory
import org.ramflux.data.admin
import org.ramflux.data.banMember
import org.ramflux.data.clearAdminFailure
import org.ramflux.data.ownedActiveAnchors
import org.ramflux.data.removeMember
import org.ramflux.data.resetGroupAgent
import org.ramflux.data.setRole

/**
 * The member list. Pages come from the session one at a time; a failed page shows the error row and loads again only on the
 * explicit "Try again" tap. A search filters the loaded rows and starts loading the remaining pages once. The AI marker is the
 * SDK's `ai_flag` merged in the session (S8); a missing display name is never replaced by the anchor. The row menu follows the
 * role of the latest info (3.3): the owner changes roles and removes or bans; an admin removes or bans plain members; nobody
 * acts on the owner row, the own row or a read-only group. Each action opens a confirmation naming the member, and only its
 * confirm button calls the session (A1), after checking again everything the menu checked. The confirmed action carries an id to
 * the session, and only the outcome for that id ends its wait: a change someone else made never produces a line. Once this account
 * is out of the group no row is listed. W: a `@HiltViewModel` constructor.
 */
@HiltViewModel
class MlsMembersViewModel(
    private val session: MlsGroupSession,
    private val contacts: ContactDirectoryRepository? = null,
    private val agents: AgentDirectoryRepository = UnavailableAgentDirectory,
    private val newActionId: () -> String = { java.util.UUID.randomUUID().toString() }
) : ViewModel() {
    @Inject constructor(
        session: MlsGroupSession,
        contacts: ContactDirectoryRepository,
        agents: AgentDirectoryRepository
    ) : this(session, contacts, agents, { java.util.UUID.randomUUID().toString() })

    constructor(
        session: MlsGroupSession,
        newActionId: () -> String = { java.util.UUID.randomUUID().toString() }
    ) : this(session, null, UnavailableAgentDirectory, newActionId)
    private var account: String? = null
    private var group: String? = null
    private var collector: Job? = null
    private var agentsJob: Job? = null
    private var lockWatch: Job? = null
    private val query = MutableStateFlow("")
    private val menu = MutableStateFlow<String?>(null)
    private val ask = MutableStateFlow<Pair<MlsMemberActionKind, String>?>(null)
    private val resetAgent = MutableStateFlow<MlsResetAgentUi?>(null)
    private val blockedAnchors = MutableStateFlow<Set<String>>(emptySet())
    private val ownedAgentAnchors = MutableStateFlow<Set<String>>(emptySet())

    /** A confirmed action waiting for its outcome: its kind, target, name and the id the session reports the outcome under. */
    private class Awaited(val kind: MlsMemberActionKind, val anchor: String, val display: String?, val actionId: String)

    private var awaited: Awaited? = null
    private val done = MutableStateFlow<MlsMemberDoneUi?>(null)

    /** The awaited action expired: its target and that person's row when it did (any change to the row clears the notice). */
    private val expired = MutableStateFlow<Pair<String, org.ramflux.data.MlsGroupMember?>?>(null)

    /** The name of the person the expired action was for, kept from the confirmation (the row may be gone from the list). */
    private var expiredDisplay: String? = null
    private var wasOut = false
    private val clock: () -> Long = System::currentTimeMillis
    private val channel = MlsScreenEvents<MlsMembersEvent>()
    val events = channel.flow
    private val shown = MutableStateFlow(MlsMembersUi())
    val state: StateFlow<MlsMembersUi> = shown

    fun onAction(action: MlsMembersAction) {
        val a = account
        val g = group
        // A member who was removed or banned asks for no member page (the session refuses it as well).
        val inGroup = shown.value.removal == null
        when (action) {
            is MlsMembersAction.Open -> open(action.account, action.groupId)
            MlsMembersAction.LoadMore -> if (a != null && g != null && inGroup) session.loadMoreMembers(a, g)
            // Before the first page is loaded "Try again" reads the first page (behind one new membership check while that is
            // unknown); afterwards it reads the failed next page.
            MlsMembersAction.Retry -> if (a != null && g != null && inGroup) {
                if (shown.value.loaded) session.loadMoreMembers(a, g) else session.loadMembers(a, g)
            }
            is MlsMembersAction.Search -> {
                query.value = action.query
                if (action.query.isNotBlank() && a != null && g != null && shown.value.hasMore && inGroup) {
                    session.loadAllMembers(a, g)
                }
            }
            is MlsMembersAction.OpenMenu -> {
                if (a != null && g != null) session.clearAdminFailure(a, g)
                done.value = null
                // The sent notice stays while the menu of the person it names is open; another person's menu clears it.
                if (expired.value?.first != action.anchor) expired.value = null
                menu.value = action.anchor
            }
            MlsMembersAction.DismissDone -> done.value = null
            MlsMembersAction.DismissSent -> expired.value = null
            // The notice's one action: a single read of the member list, only on this tap; the list itself then tells.
            MlsMembersAction.RefreshSent -> if (a != null && g != null && inGroup && expired.value != null) {
                expired.value = null
                session.refreshMembers(a, g)
            }
            MlsMembersAction.CloseMenu -> menu.value = null
            is MlsMembersAction.Choose -> {
                val anchor = menu.value
                menu.value = null
                val row = shown.value.rows.firstOrNull { it.anchor == anchor }
                // The entry must be one the row offers and the group must be free; the confirmation comes next.
                if (anchor != null && row != null && action.kind in row.actions && !shown.value.busy && !shown.value.paced) {
                    ask.value = action.kind to anchor
                }
            }
            MlsMembersAction.CancelConfirm -> ask.value = null
            MlsMembersAction.Confirm -> {
                val pending = ask.value
                ask.value = null
                done.value = null
                val now = shown.value
                val row = pending?.let { p -> now.rows.firstOrNull { it.anchor == p.second } }
                // Everything the menu checked must still hold at the tap: otherwise nothing is called and no wait starts (the
                // screen already shows why: the row moved, the busy row or the pacing notice).
                val still = row != null && pending.first in row.actions && !now.busy && !now.paced && now.removal == null
                if (still && a != null && g != null) {
                    val id = newActionId()
                    expired.value = null
                    if (pending.first == MlsMemberActionKind.BLOCK_LOCAL) {
                        blockedAnchors.value = blockedAnchors.value + pending.second
                        done.value = MlsMemberDoneUi(MlsMemberActionKind.BLOCK_LOCAL, row.display)
                        contacts?.let { repo ->
                            viewModelScope.launch {
                                val list = (repo.contacts(a) as? ClientResult.Ready)?.value.orEmpty()
                                val match = list.firstOrNull { it.root == pending.second || it.principal == pending.second }
                                if (match != null) {
                                    repo.submit(
                                        ContactCommand(a, id, ContactOperation.BLOCK_CONTACT, match.id, match.principal),
                                        confirmed = true
                                    )
                                }
                            }
                        }
                    } else {
                        awaited = Awaited(pending.first, pending.second, row.display, id)
                        when (pending.first) {
                            MlsMemberActionKind.MAKE_ADMIN -> session.setRole(a, g, pending.second, MlsGroupRole.ADMIN, id)
                            MlsMemberActionKind.MAKE_MEMBER -> session.setRole(a, g, pending.second, MlsGroupRole.MEMBER, id)
                            MlsMemberActionKind.REMOVE -> session.removeMember(a, g, pending.second, id)
                            MlsMemberActionKind.BAN -> session.banMember(a, g, pending.second, id)
                            MlsMemberActionKind.BLOCK_LOCAL -> Unit
                        }
                    }
                }
            }
            is MlsMembersAction.AskResetAgent -> {
                val row = shown.value.rows.firstOrNull { it.anchor == action.anchor }
                if (row != null && row.canResetAgent && shown.value.removal == null) {
                    resetAgent.value = MlsResetAgentUi(action.anchor, action.display ?: row.display)
                }
            }
            MlsMembersAction.CancelResetAgent -> resetAgent.value = null
            MlsMembersAction.ConfirmResetAgent -> {
                val chosen = resetAgent.value
                resetAgent.value = null
                val row = chosen?.let { c -> shown.value.rows.firstOrNull { it.anchor == c.anchor } }
                if (chosen != null && row != null && row.canResetAgent && a != null && g != null && inGroup) {
                    viewModelScope.launch { session.resetGroupAgent(a, g, chosen.anchor) }
                }
            }
            MlsMembersAction.Back -> channel.send(MlsMembersEvent.Back)
        }
    }

    private class Inputs(
        val admin: org.ramflux.data.MlsAdminState,
        val timeline: org.ramflux.data.MlsTimelineState,
        val menu: String?,
        val ask: Pair<MlsMemberActionKind, String>?,
        val resetAgent: MlsResetAgentUi?
    )

    private data class Quad<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)

    /**
     * Ends the wait only on the session's outcome for the awaited action id. APPLIED gives the completion line when the member
     * list shows the change for that person (the row left, or has the new role), in the same frame; otherwise no line. REFUSED,
     * NOT_STARTED and EXITED end it silently (the refusal line or the notice says why). EXPIRED shows the sent notice. An outcome
     * for another id, or a list change with no outcome for this id, changes nothing.
     */
    private fun settle(admin: org.ramflux.data.MlsAdminState, members: org.ramflux.data.MlsMembersState): MlsMemberDoneUi? {
        val wait = awaited ?: return null
        val outcome = admin.outcome?.takeIf { it.actionId == wait.actionId } ?: return null
        awaited = null
        val row = members.rows.firstOrNull { it.anchor == wait.anchor }
        return when (outcome.result) {
            MlsAdminResult.APPLIED -> {
                val shows = when (wait.kind) {
                    MlsMemberActionKind.REMOVE, MlsMemberActionKind.BAN -> members.loaded && row == null
                    MlsMemberActionKind.MAKE_ADMIN -> row?.role == MlsGroupRole.ADMIN
                    MlsMemberActionKind.MAKE_MEMBER -> row?.role == MlsGroupRole.MEMBER
                    MlsMemberActionKind.BLOCK_LOCAL -> true
                }
                if (shows) MlsMemberDoneUi(wait.kind, wait.display).also { done.value = it } else null
            }
            MlsAdminResult.EXPIRED -> {
                expiredDisplay = wait.display
                expired.value = wait.anchor to row
                null
            }
            else -> null
        }
    }

    private fun actionsFor(
        myRole: MlsGroupRole?,
        readOnly: Boolean,
        row: org.ramflux.data.MlsGroupMember,
        blocked: Set<String>
    ): List<MlsMemberActionKind> {
        if (readOnly || row.isMe) return emptyList()
        return buildList {
            if (row.role != MlsGroupRole.OWNER) {
                when {
                    myRole == MlsGroupRole.OWNER -> {
                        add(if (row.role == MlsGroupRole.ADMIN) MlsMemberActionKind.MAKE_MEMBER else MlsMemberActionKind.MAKE_ADMIN)
                        add(MlsMemberActionKind.REMOVE)
                        add(MlsMemberActionKind.BAN)
                    }
                    myRole == MlsGroupRole.ADMIN && row.role != MlsGroupRole.ADMIN -> {
                        add(MlsMemberActionKind.REMOVE)
                        add(MlsMemberActionKind.BAN)
                    }
                }
            }
            if (row.anchor !in blocked) add(MlsMemberActionKind.BLOCK_LOCAL)
        }
    }

    private fun open(account: String, group: String) {
        if (this.account == account && this.group == group) return
        this.account = account
        this.group = group
        channel.reopened()
        wasOut = false
        val cachedMembers = session.membersSnapshot(account, group)
        val cachedInfo = session.infoSnapshot(account, group)
        val cachedTimeline = session.timelineSnapshot(account, group)
        val cachedAdmin = session.adminSnapshot(account, group)
        if (cachedMembers.loaded || cachedInfo.group != null) {
            val readOnly = cachedTimeline.readOnly != null
            val myRole = cachedInfo.group?.myRole
            val canAdminReset = myRole != null && MlsAdminRules.isAdmin(myRole) && !readOnly
            val listed = if (cachedTimeline.readOnly != null) emptyList() else cachedMembers.rows
            shown.value = MlsMembersUi(
                rows = listed.map {
                    MlsMemberUi(
                        it.anchor,
                        it.display,
                        it.role,
                        it.aiFlag,
                        it.devices,
                        it.isMe,
                        actionsFor(myRole, readOnly, it, blockedAnchors.value),
                        updating = false,
                        canResetAgent = !readOnly && it.aiFlag && canAdminReset
                    )
                }.toImmutableList(),
                loading = !cachedMembers.loaded,
                loaded = cachedMembers.loaded,
                hasMore = cachedMembers.cursor != null,
                failure = cachedMembers.failure,
                groupName = cachedInfo.group?.name,
                busy = cachedAdmin.busy,
                details = cachedInfo.group?.let { MlsDetailsUi(it.hostNode, it.tier, it.lastLogSeq) },
                removal = cachedTimeline.readOnly
            )
        }
        session.watch(account)
        // Info first: while the membership is unknown it is the one read that goes out, and the member read waits for it.
        session.loadInfo(account, group)
        session.loadMembers(account, group)
        lockWatch?.cancel()
        agentsJob?.cancel()
        ownedAgentAnchors.value = emptySet()
        agentsJob = viewModelScope.launch {
            val loaded = agents.ownedActiveAnchors(account)
            if (this@MlsMembersViewModel.account == account && this@MlsMembersViewModel.group == group) {
                ownedAgentAnchors.value = loaded
            }
        }
        lockWatch = dropOnLock(session, account) {
            // The action menu, the confirmation and the search close and are dropped; the page closes.
            collector?.cancel()
            agentsJob?.cancel()
            menu.value = null
            ask.value = null
            resetAgent.value = null
            awaited = null
            done.value = null
            expired.value = null
            blockedAnchors.value = emptySet()
            ownedAgentAnchors.value = emptySet()
            query.value = ""
            shown.value = MlsMembersUi()
            this.account = null
            this.group = null
            channel.lockBack(MlsMembersEvent.Back)
        }
        collector?.cancel()
        collector = viewModelScope.launch {
            combine(
                combine(session.members(account, group), session.info(account, group), query, done, expired) { m, i, q, d, e ->
                    Quad(m, i, q, d to e)
                },
                combine(
                    session.admin(account, group),
                    session.timeline(account, group),
                    menu,
                    ask,
                    resetAgent
                ) { a, t, m, k, r -> Inputs(a, t, m, k, r) },
                combine(blockedAnchors, ownedAgentAnchors) { blocked, owned -> blocked to owned }
            ) { (members, info, text, lines), rest, (blocked, ownedAgents) ->
                val (doneLine, expiredFor) = lines
                val admin = rest.admin
                val timeline = rest.timeline
                val menuAnchor = rest.menu
                val asked = rest.ask
                val resetAsk = rest.resetAgent
                val needle = text.trim().lowercase()
                val readOnly = timeline.readOnly != null
                val myRole = info.group?.myRole
                val canAdminReset = myRole != null && MlsAdminRules.isAdmin(myRole) && !readOnly
                val now = clock()
                val busyTarget = (admin.slot ?: admin.pending?.action)?.takeIf {
                    it.kind == MlsAdminKind.ROLE || it.kind == MlsAdminKind.REMOVE || it.kind == MlsAdminKind.BAN
                }?.target
                // Out of the group (left, removed, banned or refused as a non-member): no member row is listed.
                val removal = timeline.readOnly
                if (wasOut && removal == null) {
                    // A member again while the screen is open: the list is read once more.
                    session.loadMembers(account, group)
                }
                wasOut = removal != null
                val finished = settle(admin, members)
                // The sent notice goes with any change to that person's row.
                val sentNotice = expiredFor?.takeIf { (anchor, row) -> members.rows.firstOrNull { it.anchor == anchor } == row }
                if (expiredFor != null && sentNotice == null) expired.value = null
                val listed = if (removal != null) emptyList() else members.rows
                val rows = listed.filter { needle.isEmpty() || it.display?.lowercase()?.contains(needle) == true }
                    .map {
                        MlsMemberUi(
                            it.anchor,
                            it.display,
                            it.role,
                            it.aiFlag,
                            it.devices,
                            it.isMe,
                            actionsFor(myRole, readOnly, it, blocked),
                            busyTarget == it.anchor,
                            canResetAgent = !readOnly && it.aiFlag && (canAdminReset || it.anchor in ownedAgents)
                        )
                    }
                val target = asked?.let { k -> members.rows.firstOrNull { it.anchor == k.second } }
                MlsMembersUi(
                    rows = rows.toImmutableList(),
                    // While the membership is unknown the member read waits for the info read: the loading row shows meanwhile.
                    loading = members.loading || (removal == null && !members.loaded && info.group == null && info.loading),
                    loaded = members.loaded,
                    hasMore = members.cursor != null,
                    failure = members.failure,
                    query = text,
                    searchProgress = if (needle.isNotEmpty() && members.loading && members.cursor != null) {
                        members.rows.size to (info.group?.members ?: 0L)
                    } else {
                        null
                    },
                    groupName = info.group?.name,
                    busy = admin.busy,
                    paced = admin.pacedUntil?.let { it > now } == true,
                    pacedUntil = admin.pacedUntil,
                    menuAnchor = menuAnchor?.takeIf { a -> rows.any { it.anchor == a && it.actions.isNotEmpty() } },
                    confirm = asked?.let { k -> target?.let { MlsMemberConfirmUi(k.first, it.anchor, it.display, it.aiFlag) } },
                    actionFailure = admin.lastFailure?.takeIf {
                        it.kind == MlsAdminKind.ROLE || it.kind == MlsAdminKind.REMOVE || it.kind == MlsAdminKind.BAN
                    }?.failure,
                    details = info.group?.let { MlsDetailsUi(it.hostNode, it.tier, it.lastLogSeq) },
                    removal = removal,
                    // A member who is no longer in the group is told that, never that an action of theirs completed.
                    done = if (readOnly) null else finished ?: doneLine,
                    pendingExpired = sentNotice?.takeIf { removal == null }?.let { (anchor, _) -> MlsMemberSentUi(anchor, expiredDisplay) },
                    resetAgent = resetAsk?.takeIf { ask -> !readOnly && (canAdminReset || ask.anchor in ownedAgents) }
                )
            }.collect { shown.value = it }
        }
    }
}
