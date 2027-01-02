// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.mlsgroups

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import java.util.UUID
import javax.inject.Inject
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import org.ramflux.data.ClientResult
import org.ramflux.data.ContactDirectoryRepository
import org.ramflux.data.MessageHistoryRepository
import org.ramflux.data.MlsAdminRules
import org.ramflux.data.MlsGroupDeepLink
import org.ramflux.data.MlsGroupInvite
import org.ramflux.data.MlsGroupNotices
import org.ramflux.data.MlsGroupSession
import org.ramflux.data.MlsScreenEvents
import org.ramflux.designsystem.kit.InvitationQr

/**
 * The invite panel (admin/owner only for creating invites per Core `1d5820e25`; list and revoke cover this account's own invites).
 * The link is held in the state and in the QR modules in memory only; both go with the view model.
 */
@HiltViewModel
class MlsInviteViewModel(
    private val session: MlsGroupSession,
    private val notices: MlsGroupNotices,
    private val clock: () -> Long = System::currentTimeMillis,
    private val contacts: ContactDirectoryRepository? = null,
    private val messages: MessageHistoryRepository? = null
) : ViewModel() {
    @Inject constructor(
        session: MlsGroupSession,
        notices: MlsGroupNotices,
        contacts: ContactDirectoryRepository,
        messages: MessageHistoryRepository
    ) : this(session, notices, System::currentTimeMillis, contacts, messages)

    private data class Local(
        val days: Int = MlsInviteUi.DEFAULT_DAYS,
        val uses: Int = MlsInviteUi.DEFAULT_USES,
        val confirm: String? = null,
        val noticePending: Boolean = false,
        val pickerOpen: Boolean = false,
        val contacts: ImmutableList<MlsInviteContactUi> = persistentListOf(),
        val sendingContacts: Boolean = false,
        val sentContactCount: Int? = null
    )

    private var account: String? = null
    private var group: String? = null
    private val local = MutableStateFlow(Local())
    private val channel = MlsScreenEvents<MlsInviteEvent>()
    val events = channel.flow
    private val shown = MutableStateFlow(MlsInviteUi())
    val state: StateFlow<MlsInviteUi> = shown

    private var collector: Job? = null
    private var lockWatch: Job? = null
    private var qr: InvitationQr? = null
    private var qrLink: String? = null

    /** Lends the QR modules to the drawing frame; nothing is copied (the Kit contract). */
    fun drawQr(block: ((Int, Int) -> Boolean) -> Unit) {
        qr?.lend(block)
    }

    fun onAction(action: MlsInviteAction) {
        val a = account
        val g = group
        when (action) {
            is MlsInviteAction.Open -> open(action)
            is MlsInviteAction.Days -> local.value = local.value.copy(days = action.days)
            is MlsInviteAction.Uses -> local.value = local.value.copy(uses = action.uses)
            MlsInviteAction.New -> if (a != null && g != null && shown.value.canInvite) {
                session.createInvite(a, g, local.value.uses, local.value.days * SECS_PER_DAY)
            }
            is MlsInviteAction.AskRevoke -> if (shown.value.canInvite) local.value = local.value.copy(confirm = action.inviteId)
            MlsInviteAction.CancelRevoke -> local.value = local.value.copy(confirm = null)
            MlsInviteAction.ConfirmRevoke -> {
                val id = local.value.confirm
                local.value = local.value.copy(confirm = null)
                if (a != null && g != null && id != null && shown.value.canInvite) session.revokeInvite(a, g, id)
            }
            MlsInviteAction.NoticeSeen -> {
                if (a != null && g != null) notices.markHostIpSeen(a, g)
                local.value = local.value.copy(noticePending = false)
            }
            MlsInviteAction.OpenContacts -> if (a != null && shown.value.canInvite) {
                local.value = local.value.copy(pickerOpen = true, sentContactCount = null)
                loadContacts(a)
            }
            MlsInviteAction.CloseContacts -> local.value = local.value.copy(pickerOpen = false)
            is MlsInviteAction.ToggleContact -> local.value = local.value.copy(
                contacts = local.value.contacts.map {
                    if (it.id == action.id) it.copy(selected = !it.selected) else it
                }.toImmutableList()
            )
            MlsInviteAction.SendContacts -> if (a != null && g != null) sendContacts(a, g)
            MlsInviteAction.DismissSent -> local.value = local.value.copy(sentContactCount = null)
            // The list is read again; while the membership is unknown that starts one new membership check first.
            MlsInviteAction.Retry -> if (a != null && g != null) session.loadInvites(a, g)
            MlsInviteAction.Back -> channel.send(MlsInviteEvent.Back)
        }
    }

    private fun loadContacts(accountId: String) {
        val repo = contacts ?: return
        viewModelScope.launch {
            val loaded = (repo.contacts(accountId) as? ClientResult.Ready)?.value.orEmpty()
            if (account == accountId) {
                val items = loaded.mapNotNull { c ->
                    val root = c.root?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                    MlsInviteContactUi(c.id, c.name?.takeIf { it.isNotBlank() } ?: c.principal, root, ai = c.ai)
                }.toImmutableList()
                local.value = local.value.copy(contacts = items)
            }
        }
    }

    private fun sendContacts(accountId: String, groupId: String) {
        val repo = contacts ?: return
        val msgRepo = messages ?: return
        val link = shown.value.link ?: return
        val selected = local.value.contacts.filter { it.selected }
        if (selected.isEmpty() || local.value.sendingContacts) return
        local.value = local.value.copy(sendingContacts = true)
        viewModelScope.launch {
            val deepLink = MlsGroupDeepLink.asDeepLink(link)
            var sent = 0
            selected.forEach { contact ->
                val convo = (repo.conversation(accountId, contact.root) as? ClientResult.Ready)?.value ?: return@forEach
                if (msgRepo.send(accountId, convo, deepLink, UUID.randomUUID().toString()) is ClientResult.Ready) {
                    sent += 1
                }
            }
            if (account == accountId && group == groupId) {
                local.value = local.value.copy(
                    pickerOpen = false,
                    sendingContacts = false,
                    sentContactCount = sent.takeIf { it > 0 },
                    contacts = local.value.contacts.map { it.copy(selected = false) }.toImmutableList()
                )
            }
        }
    }

    private fun open(action: MlsInviteAction.Open) {
        if (account == action.account && group == action.groupId) return
        account = action.account
        group = action.groupId
        channel.reopened()
        local.value = Local(noticePending = action.fromCreate && !notices.hostIpSeen(action.account, action.groupId))
        session.watch(action.account)
        // The approval setting decides the note of the panel; one read when it opens. It goes first: while the membership is
        // unknown it is the one read that goes out, and the invite list waits for it.
        session.loadInfo(action.account, action.groupId)
        session.loadInvites(action.account, action.groupId)
        lockWatch?.cancel()
        lockWatch = dropOnLock(session, action.account) {
            // The link, its QR, the revoke confirmation and the notice go with the lock; the panel closes.
            collector?.cancel()
            qr?.close()
            qr = null
            qrLink = null
            local.value = Local()
            shown.value = MlsInviteUi()
            account = null
            group = null
            channel.lockBack(MlsInviteEvent.Back)
        }
        collector?.cancel()
        collector = viewModelScope.launch {
            combine(
                session.invites(action.account, action.groupId),
                session.info(action.account, action.groupId),
                local
            ) { invites, info, local ->
                Triple(invites, info, local)
            }.collect { (invites, info, local) ->
                val now = clock()
                val live = invites.invites.firstOrNull { !it.revoked && !expired(it, now) }
                val link: MlsGroupInvite? = invites.fresh ?: live
                ensureQr(link?.link)
                val canInvite = info.group?.let { MlsAdminRules.isAdmin(it.myRole) } ?: false
                shown.value = MlsInviteUi(
                    link = link?.link,
                    linkUsesLeft = link?.usesLeft,
                    linkMaxUses = link?.maxUses,
                    linkExpiresAt = link?.expiresAt,
                    qrModules = qr?.modules ?: 0,
                    rows = invites.invites.map {
                        MlsInviteRowUi(
                            it.inviteId,
                            it.maxUses,
                            it.usesLeft,
                            it.expiresAt,
                            it.revoked,
                            expired(it, now),
                            it.inviteId in invites.revoking
                        )
                    }.toImmutableList(),
                    ttlDays = local.days,
                    maxUses = local.uses,
                    approval = info.group?.approval,
                    // While the membership is unknown the invite read waits for the info read: the list is loading meanwhile.
                    loading = invites.loading || (!invites.loaded && info.group == null && info.loading),
                    creating = invites.creating,
                    confirmRevoke = local.confirm,
                    failure = invites.failure?.takeIf { invites.loaded },
                    listFailure = invites.failure?.takeIf { !invites.loaded },
                    hostNotice = if (local.noticePending && info.group != null) info.group?.hostNode.orEmpty() else null,
                    canInvite = canInvite,
                    pickerOpen = local.pickerOpen,
                    contacts = local.contacts,
                    sendingContacts = local.sendingContacts,
                    sentContactCount = local.sentContactCount
                )
            }
        }
    }

    private fun expired(invite: MlsGroupInvite, now: Long) = invite.expiresAt?.let { it <= now } == true

    private fun ensureQr(link: String?) {
        if (link == qrLink) return
        qr?.close()
        qr = link?.let { InvitationQr.encode(it.toCharArray()) }
        qrLink = link
    }

    override fun onCleared() {
        qr?.close()
        qr = null
        qrLink = null
        shown.value = MlsInviteUi()
    }

    private companion object {
        const val SECS_PER_DAY = 86_400L
    }
}
