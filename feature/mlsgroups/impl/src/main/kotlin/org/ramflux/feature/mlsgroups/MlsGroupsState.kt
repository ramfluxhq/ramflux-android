// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.mlsgroups

import androidx.compose.runtime.Immutable
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import org.ramflux.data.MlsFailure
import org.ramflux.data.MlsGroupPendingReason
import org.ramflux.data.MlsGroupRefusal

/** One row of the groups list. Names and snippets are peer data and are always drawn through the untrusted text primitive. */
@Immutable
data class MlsGroupRowUi(
    val id: String,
    val name: String,
    val members: Long,
    val agents: Long,
    val lastActivityAt: Long?,
    val unread: Long,
    val unreadMentions: Long,
    val snippet: String?,
    val catchUp: Boolean,
    val avatarPath: String? = null,
    val avatarId: String? = null,
    val syncing: Boolean = false,
    val attachmentPreview: Boolean = false,
    val voiceNotePreview: Boolean = false,
    val voiceNoteDuration: String? = null,
    val pinned: Boolean = false
) {
    override fun toString() = "MlsGroupRowUi(<redacted>)"
}

/** A join request that waits for approval. */
@Immutable
data class MlsPendingRowUi(val requestId: String, val reason: MlsGroupPendingReason, val expiresAt: Long?) {
    override fun toString() = "MlsPendingRowUi(<redacted>)"
}

/** What the join sheet shows for its own attempt. */
sealed interface MlsJoinResultUi {
    data class Joined(val groupId: String) : MlsJoinResultUi {
        override fun toString() = "Joined(<redacted>)"
    }

    data class Pending(val reason: MlsGroupPendingReason, val expiresAt: Long?) : MlsJoinResultUi

    /** [groupId] is the group "Open group" navigates to; the groups list when it is null. */
    data class Refused(
        val reason: MlsGroupRefusal,
        val expiredAt: Long?,
        val retryAfterSecs: Long?,
        val groupId: String?
    ) : MlsJoinResultUi {
        override fun toString() = "Refused(<redacted>)"
    }

    data class Failed(val failure: MlsFailure) : MlsJoinResultUi
}

@Immutable
data class MlsJoinSheetUi(
    val link: String = "",
    val joining: Boolean = false,
    val result: MlsJoinResultUi? = null
) {
    override fun toString() = "MlsJoinSheetUi(<redacted>)"
}

@Immutable
data class MlsGroupsState(
    val rows: ImmutableList<MlsGroupRowUi> = persistentListOf(),
    val pending: ImmutableList<MlsPendingRowUi> = persistentListOf(),
    val loading: Boolean = false,
    val loadingMore: Boolean = false,
    val loaded: Boolean = false,
    val failure: MlsFailure? = null,
    /** The join sheet, while it is open. */
    val join: MlsJoinSheetUi? = null,
    /** Pending join request awaiting cancel confirmation (`group.join.cancel`). */
    val confirmCancelRequestId: String? = null,
    /** Group row whose long-press action sheet is open on the Groups tab; null when closed. */
    val menuGroup: MlsGroupRowUi? = null,
    /** Group row awaiting destructive Delete Conversation confirmation (`group.purge`); null when closed. */
    val confirmDeleteGroup: MlsGroupRowUi? = null,
    /** True while `group.purge` is in flight. */
    val deletingGroup: Boolean = false
) {
    override fun toString() = "MlsGroupsState(<redacted>)"
}

sealed interface MlsGroupsAction {
    data class Open(val account: String) : MlsGroupsAction
    data object Refresh : MlsGroupsAction
    data object LoadMore : MlsGroupsAction
    data class OpenGroup(val groupId: String, val name: String? = null) : MlsGroupsAction
    data object NewGroup : MlsGroupsAction
    data object OpenJoin : MlsGroupsAction
    data class OpenJoinWithLink(val link: String) : MlsGroupsAction {
        override fun toString() = "OpenJoinWithLink(<redacted>)"
    }
    data object CloseJoin : MlsGroupsAction
    data class Link(val text: String) : MlsGroupsAction {
        override fun toString() = "Link(<redacted>)"
    }

    /** The text of the clipboard, read on the Paste tap only. */
    data class Paste(val text: String) : MlsGroupsAction {
        override fun toString() = "Paste(<redacted>)"
    }

    data object Submit : MlsGroupsAction

    /** "Open group" of a join outcome. */
    data class OpenJoined(val groupId: String?) : MlsGroupsAction
    data class AskCancelPending(val requestId: String) : MlsGroupsAction
    data object DismissCancelPending : MlsGroupsAction
    data object ConfirmCancelPending : MlsGroupsAction
    data class OpenRowMenu(val groupId: String) : MlsGroupsAction
    data object DismissRowMenu : MlsGroupsAction
    data class PinGroup(val groupId: String, val pinned: Boolean) : MlsGroupsAction
    data class ArchiveGroup(val groupId: String) : MlsGroupsAction
    data class HideGroup(val groupId: String) : MlsGroupsAction
    data class AskDeleteGroup(val groupId: String) : MlsGroupsAction
    data object ConfirmDeleteGroup : MlsGroupsAction
    data object DismissDeleteGroup : MlsGroupsAction
    data object Back : MlsGroupsAction
}

sealed interface MlsGroupsEvent {
    data class OpenGroup(val account: String, val groupId: String, val name: String? = null) : MlsGroupsEvent
    data object NewGroup : MlsGroupsEvent
    data object Back : MlsGroupsEvent
}

// ---- create ----------------------------------------------------------------------------------------------------------

@Immutable
data class MlsInviteContactUi(
    val id: String,
    val name: String,
    val root: String,
    val selected: Boolean = false,
    val ai: Boolean = false
) {
    override fun toString() = "MlsInviteContactUi(<redacted>)"
}

@Immutable
data class MlsCreateUi(
    val name: String = "",
    val description: String = "",
    val approval: Boolean = true,
    val creating: Boolean = false,
    val nameError: org.ramflux.data.MlsNameError? = null,
    val descriptionError: org.ramflux.data.MlsDescriptionError? = null,
    val failure: MlsFailure? = null,
    val contacts: ImmutableList<MlsInviteContactUi> = persistentListOf()
) {
    override fun toString() = "MlsCreateUi(<redacted>)"
}

sealed interface MlsCreateAction {
    data class Open(val account: String) : MlsCreateAction
    data class Name(val text: String) : MlsCreateAction
    data class Description(val text: String) : MlsCreateAction {
        override fun toString() = "Description(<redacted>)"
    }
    data class Approval(val on: Boolean) : MlsCreateAction
    data class ToggleContact(val id: String) : MlsCreateAction
    data object Submit : MlsCreateAction
    data object Back : MlsCreateAction
}

sealed interface MlsCreateEvent {
    /** The group exists: open it, then its invite panel. */
    data class Created(val account: String, val groupId: String) : MlsCreateEvent
    data object Back : MlsCreateEvent
}

// ---- invites ---------------------------------------------------------------------------------------------------------

@Immutable
data class MlsInviteRowUi(
    val id: String,
    val maxUses: Long?,
    val usesLeft: Long?,
    val expiresAt: Long?,
    val revoked: Boolean,
    val expired: Boolean,
    val revoking: Boolean
) {
    override fun toString() = "MlsInviteRowUi(<redacted>)"
}

@Immutable
data class MlsInviteUi(
    /** The link of the panel: the invite just created, else the newest usable one. Held in memory only (S1). */
    val link: String? = null,
    val linkUsesLeft: Long? = null,
    val linkMaxUses: Long? = null,
    val linkExpiresAt: Long? = null,
    val qrModules: Int = 0,
    val rows: ImmutableList<MlsInviteRowUi> = persistentListOf(),
    val ttlDays: Int = DEFAULT_DAYS,
    val maxUses: Int = DEFAULT_USES,
    /** The approval setting once the group is read; the secret note follows it, and there is no note before it is known. */
    val approval: Boolean? = null,
    val loading: Boolean = false,
    val creating: Boolean = false,
    val confirmRevoke: String? = null,
    val failure: MlsFailure? = null,
    /** The invite list could not be read (nor the membership check it waits for): the failure with "Try again" replaces the list. */
    val listFailure: MlsFailure? = null,
    /** The one-time `host_ip_visible` notice, after the panel of a new group. */
    val hostNotice: String? = null,
    val canInvite: Boolean = true,
    val pickerOpen: Boolean = false,
    val contacts: ImmutableList<MlsInviteContactUi> = persistentListOf(),
    val sendingContacts: Boolean = false,
    val sentContactCount: Int? = null
) {
    override fun toString() = "MlsInviteUi(<redacted>)"

    companion object {
        const val DEFAULT_DAYS = 7
        const val DEFAULT_USES = 100
        val DAYS = listOf(1, 7)
        val USES = listOf(1, 10, 100)
    }
}

sealed interface MlsInviteAction {
    data class Open(val account: String, val groupId: String, val fromCreate: Boolean) : MlsInviteAction
    data class Days(val days: Int) : MlsInviteAction
    data class Uses(val uses: Int) : MlsInviteAction
    data object New : MlsInviteAction
    data class AskRevoke(val inviteId: String) : MlsInviteAction
    data object CancelRevoke : MlsInviteAction
    data object ConfirmRevoke : MlsInviteAction
    data object NoticeSeen : MlsInviteAction

    /** "Try again" on a list that could not be read: one new read (behind the membership check while that is unknown). */
    data object Retry : MlsInviteAction
    data object OpenContacts : MlsInviteAction
    data object CloseContacts : MlsInviteAction
    data class ToggleContact(val id: String) : MlsInviteAction
    data object SendContacts : MlsInviteAction
    data object DismissSent : MlsInviteAction
    data object Back : MlsInviteAction
}

sealed interface MlsInviteEvent {
    data object Back : MlsInviteEvent
}

// ---- info ------------------------------------------------------------------------------------------------------------

@Immutable
data class MlsInfoUi(
    /** The group has been read: until then the page shows a neutral loading state and no approval, push or count row. */
    val known: Boolean = false,
    val name: String? = null,
    val description: String = "",
    val members: Long = 0,
    val agents: Long = 0,
    val approval: Boolean = false,
    val push: org.ramflux.data.MlsGroupPush = org.ramflux.data.MlsGroupPush.UNKNOWN,
    val hostNode: String? = null,
    val hostIpVisible: Boolean = false,
    val canInvite: Boolean = true,
    val loading: Boolean = false,
    val failure: MlsFailure? = null,
    val confirmLeave: Boolean = false,
    val ownerLeaveSheet: Boolean = false,
    val dissolveDialog: Boolean = false,
    val dissolving: Boolean = false,
    val dissolveFailure: MlsFailure? = null,
    val leaving: Boolean = false,
    val leaveFailure: MlsFailure? = null,
    val left: Boolean = false,
    /** Left, removed or banned: no invite can be made or revoked any more. */
    val readOnly: Boolean = false,
    val owner: Boolean = false,
    val admin: MlsInfoAdminUi = MlsInfoAdminUi(),
    /**
     * This account is out of the group (left, removed, banned or not a member): the name and this notice show, and nothing that
     * acts on the group or describes it is offered.
     */
    val removal: org.ramflux.data.MlsReadOnly? = null,
    /** The core offers ownership transfer: an owner whose leave is refused is told to transfer ownership first. */
    val ownerTransfer: Boolean = false,
    val avatarId: String? = null,
    val avatarPath: String? = null,
    val avatarSaving: Boolean = false,
    val avatarInvalid: Boolean = false,
    val avatarFailure: MlsFailure? = null,
    val editingDescription: Boolean = false,
    val descriptionDraft: String = "",
    val descriptionError: org.ramflux.data.MlsDescriptionError? = null,
    val descriptionSaving: Boolean = false,
    val descriptionFailure: MlsFailure? = null,
    val syncing: Boolean = false
) {
    override fun toString() = "MlsInfoUi(<redacted>)"
}

sealed interface MlsInfoAction {
    data class Open(val account: String, val groupId: String) : MlsInfoAction
    data object Refresh : MlsInfoAction
    data object AskLeave : MlsInfoAction
    data object CancelLeave : MlsInfoAction
    data object ConfirmLeave : MlsInfoAction
    data object DismissOwnerLeave : MlsInfoAction
    data object Transfer : MlsInfoAction
    data object AskDissolve : MlsInfoAction
    data object CancelDissolve : MlsInfoAction
    data object ConfirmDissolve : MlsInfoAction
    data object Bans : MlsInfoAction
    data object Invites : MlsInfoAction
    data object Requests : MlsInfoAction
    data object Settings : MlsInfoAction
    data class Push(val push: org.ramflux.data.MlsGroupPush) : MlsInfoAction
    data object Members : MlsInfoAction
    data object PickAvatar : MlsInfoAction
    data class UploadAvatar(val bytes: ByteArray) : MlsInfoAction {
        override fun toString() = "UploadAvatar(<redacted>)"
    }
    data object ClearAvatar : MlsInfoAction
    data object EditDescription : MlsInfoAction
    data class DescriptionDraft(val text: String) : MlsInfoAction {
        override fun toString() = "DescriptionDraft(<redacted>)"
    }
    data object SaveDescription : MlsInfoAction
    data object CancelEditDescription : MlsInfoAction
    data object Back : MlsInfoAction
}

sealed interface MlsInfoEvent {
    data class Invites(val account: String, val groupId: String) : MlsInfoEvent
    data class Members(val account: String, val groupId: String) : MlsInfoEvent
    data class Requests(val account: String, val groupId: String) : MlsInfoEvent
    data class Settings(val account: String, val groupId: String) : MlsInfoEvent
    data class Bans(val account: String, val groupId: String) : MlsInfoEvent
    data class Transfer(val account: String, val groupId: String) : MlsInfoEvent
    data object PickAvatar : MlsInfoEvent
    data object Back : MlsInfoEvent
}

// ---- members ---------------------------------------------------------------------------------------------------------

@Immutable
data class MlsMemberUi(
    val anchor: String,
    val display: String?,
    val role: org.ramflux.data.MlsGroupRole,
    val ai: Boolean,
    val devices: Long,
    val me: Boolean,
    /** The actions the signed-in role may take on this row (3.3); empty for the owner row, the own row and read-only groups. */
    val actions: List<MlsMemberActionKind> = emptyList(),
    /** An admin action on this member is running or waits for its event: "Updating…". */
    val updating: Boolean = false,
    /** True when the signed-in owner/admin may reset this AI agent's shared group history (`/new`). */
    val canResetAgent: Boolean = false
) {
    override fun toString() = "MlsMemberUi(<redacted>)"
}

@Immutable
data class MlsResetAgentUi(val anchor: String, val display: String?) {
    override fun toString() = "MlsResetAgentUi(<redacted>)"
}

@Immutable
data class MlsMembersUi(
    val rows: ImmutableList<MlsMemberUi> = persistentListOf(),
    val loading: Boolean = false,
    val loaded: Boolean = false,
    val hasMore: Boolean = false,
    val failure: MlsFailure? = null,
    val query: String = "",
    /** While a search loads the remaining pages: loaded rows and the group's member count. */
    val searchProgress: Pair<Int, Long>? = null,
    val groupName: String? = null,
    /** Another admin commit is running or waits for its event: every entry is disabled with the busy text. */
    val busy: Boolean = false,
    val paced: Boolean = false,
    val pacedUntil: Long? = null,
    /** The anchor whose action menu is open. */
    val menuAnchor: String? = null,
    val confirm: MlsMemberConfirmUi? = null,
    /** The typed refusal of the last member action, until the next one starts. */
    val actionFailure: MlsFailure? = null,
    /** The group evidence under the collapsed "Technical details" at the bottom of the list; null until the group is read. */
    val details: MlsDetailsUi? = null,
    /** This account is out of the group (left, removed, banned or not a member): the notice shows and no row is listed. */
    val removal: org.ramflux.data.MlsReadOnly? = null,
    /** The last member action this screen confirmed has completed. */
    val done: MlsMemberDoneUi? = null,
    /** The last confirmed action was committed, but the list did not show it within the bound: the neutral sent notice. */
    val pendingExpired: MlsMemberSentUi? = null,
    /** Pending confirmation to reset an AI agent member's shared group history (`/new`). */
    val resetAgent: MlsResetAgentUi? = null
) {
    override fun toString() = "MlsMembersUi(<redacted>)"
}

/**
 * The sent notice of an expired wait: [target] is the person the action was for (null for an action without one, which keeps
 * the sentence without a name), [display] that person's name (peer data; null for an unnamed person).
 */
@Immutable
data class MlsMemberSentUi(val target: String?, val display: String?) {
    override fun toString() = "MlsMemberSentUi(<redacted>)"
}

sealed interface MlsMembersAction {
    data class Open(val account: String, val groupId: String) : MlsMembersAction
    data object LoadMore : MlsMembersAction
    data object Retry : MlsMembersAction
    data class Search(val query: String) : MlsMembersAction
    data class OpenMenu(val anchor: String) : MlsMembersAction
    data object CloseMenu : MlsMembersAction
    data class Choose(val kind: MlsMemberActionKind) : MlsMembersAction
    data object Confirm : MlsMembersAction
    data object CancelConfirm : MlsMembersAction
    data object DismissDone : MlsMembersAction
    data object DismissSent : MlsMembersAction

    /** "Refresh" on the sent notice: one read of the member list, only on this tap; the notice goes with the tap. */
    data object RefreshSent : MlsMembersAction
    data class AskResetAgent(val anchor: String, val display: String?) : MlsMembersAction {
        override fun toString() = "AskResetAgent(<redacted>)"
    }
    data object ConfirmResetAgent : MlsMembersAction
    data object CancelResetAgent : MlsMembersAction
    data object Back : MlsMembersAction
}

sealed interface MlsMembersEvent {
    data object Back : MlsMembersEvent
}
