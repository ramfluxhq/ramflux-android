// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.chat

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import java.io.File
import javax.inject.Inject
import kotlinx.collections.immutable.toImmutableList
import kotlinx.collections.immutable.toPersistentMap
import kotlinx.collections.immutable.toPersistentSet
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive
import org.ramflux.data.AgentDirectoryRepository
import org.ramflux.data.ChatReaction
import org.ramflux.data.ClientOutcome
import org.ramflux.data.ClientResult
import org.ramflux.data.MediaStager
import org.ramflux.data.MlsAdminKind
import org.ramflux.data.MlsAdminRules
import org.ramflux.data.MlsAdminState
import org.ramflux.data.MlsFailure
import org.ramflux.data.MlsGroupCatchUp
import org.ramflux.data.MlsGroupNotices
import org.ramflux.data.MlsGroupPost
import org.ramflux.data.MlsGroupPostKind
import org.ramflux.data.MlsGroupPostState
import org.ramflux.data.MlsGroupSession
import org.ramflux.data.MlsGroupWarning
import org.ramflux.data.MlsInfoState
import org.ramflux.data.MlsLine
import org.ramflux.data.MlsLines
import org.ramflux.data.MlsMembersState
import org.ramflux.data.MlsReadOnly
import org.ramflux.data.MlsScreenEvents
import org.ramflux.data.MlsTimelineState
import org.ramflux.data.MlsTimelineWindow
import org.ramflux.data.NoMediaStager
import org.ramflux.data.NotepadSpec
import org.ramflux.data.StickerGuard
import org.ramflux.data.UnavailableAgentDirectory
import org.ramflux.data.VoiceTranscriptUiState
import org.ramflux.data.admin
import org.ramflux.data.cachedAttachment
import org.ramflux.data.cards.CardEvent
import org.ramflux.data.cards.CardReply
import org.ramflux.data.cards.CardSessionRepository
import org.ramflux.data.cards.CardSlotOutcome
import org.ramflux.data.cards.UnavailableCardSessionRepository
import org.ramflux.data.downloadAttachment
import org.ramflux.data.epoch
import org.ramflux.data.hideWarning
import org.ramflux.data.loadAvatar
import org.ramflux.data.markVoicePlayed
import org.ramflux.data.ownedActiveAnchors
import org.ramflux.data.resetGroupAgent
import org.ramflux.data.sendAttachment
import org.ramflux.data.skipCatchUp
import org.ramflux.data.transcribeVoiceNote
import org.ramflux.data.voidCommit
import org.ramflux.designsystem.UiText
import org.ramflux.designsystem.failureSentence
import org.ramflux.designsystem.uiText
import org.ramflux.feature.chat.impl.R

/**
 * An MLS group on the shared chat screen. It is a plain view model over [MlsGroupSession] (no outbox, no Hilt, no direct-chat
 * code): the session owns every call and every outcome, so a send, a delete or a refusal is recorded when this chat is gone.
 * It handles the actions an MLS group supports: send, retry, discard, load older, delete for everyone (confirmed), refresh,
 * mentions, reply and copy. Attachments and cards are not sent from a group (L2). W: a `@HiltViewModel` constructor and the
 * navigation entry.
 */
@HiltViewModel
class MlsGroupChatViewModel(
    private val session: MlsGroupSession,
    private val notices: MlsGroupNotices,
    private val clock: () -> Long = System::currentTimeMillis,
    private val agents: AgentDirectoryRepository = UnavailableAgentDirectory,
    private val stager: MediaStager = NoMediaStager,
    private val cards: CardSessionRepository = UnavailableCardSessionRepository()
) : ViewModel() {
    @Inject constructor(
        session: MlsGroupSession,
        notices: MlsGroupNotices,
        agents: AgentDirectoryRepository,
        stager: MediaStager,
        cards: CardSessionRepository
    ) : this(session, notices, System::currentTimeMillis, agents, stager, cards)
    private data class Ids(val account: String, val group: String, val title: String?)

    private data class Local(
        val draft: String = "",
        val draftCursor: Int = 0,
        val composer: ComposerMode = ComposerMode.SEND,
        val actionTarget: String? = null,
        val selectedId: String? = null,
        val deleteTarget: String? = null,
        val mentionDismissedAt: Int? = null,
        /** anchor to the name put into the draft; only names still in the draft are sent as mentions. */
        val picked: Map<String, String> = emptyMap(),
        val noticePending: Boolean = false,
        /** The skip dialog is open. */
        val skipOpen: Boolean = false,
        /** The log position the void confirmation is for. */
        val voidTarget: Long? = null,
        /** "Show" was tapped and the placeholder row is not loaded yet: older pages load (M2 path) until it is, at most [SHOW_PAGES]. */
        val showPending: Boolean = false,
        val showPages: Int = 0,
        val scrollTo: MlsScrollTarget? = null,
        /** Pending confirmation to reset a hosted agent's shared group history (`anchor to displayName`). */
        val resetAgentTarget: Pair<String, String>? = null,
        val downloads: Map<String, String> = emptyMap(),
        val downloading: Set<String> = emptySet(),
        val failedDownloads: Map<String, String> = emptyMap(),
        val viewerKey: String? = null,
        val pendingViewerKey: String? = null,
        val attachmentError: UiText? = null,
        val cardStale: Map<String, Pair<String, Long>> = emptyMap(),
        val cardNotice: UiText? = null,
        val transcriptOverrides: Map<String, VoiceTranscriptUiState> = emptyMap(),
        val collapsedTranscriptPostIds: Set<String> = emptySet()
    ) {
        override fun toString() = "Local(<redacted>)"
    }

    private data class ScreenInputs(
        val local: Local,
        val avatar: Pair<String?, String?>,
        val ownedAgents: Set<String>,
        val cardRevision: Long,
        val cardSync: Long
    )

    private val ids = MutableStateFlow<Ids?>(null)
    private var lockWatch: Job? = null
    private var avatarWatch: Job? = null
    private var ownedAgentsJob: Job? = null
    private var ownedAgentsLoaded = false
    private var cardSyncJob: Job? = null
    private var transientNoticeJob: Job? = null
    private val groupAvatar = MutableStateFlow<Pair<String?, String?>>(null to null)
    private val ownedAgentAnchors = MutableStateFlow<Set<String>>(emptySet())
    private val cardSyncRevision = MutableStateFlow(0L)
    private var cardLook = CardLook("en", false)
    private val cardOpenAttempted = HashSet<String>()
    private val cardQueue = ArrayDeque<String>()
    private val inputNoticeAt = HashMap<String, Long>()
    private val transcribeJobs = HashMap<String, Job>()
    private val local = MutableStateFlow(Local())
    private val channel = MlsScreenEvents<ChatEvent>()
    val events = channel.flow

    private data class Remote(
        val timeline: MlsTimelineState,
        val members: MlsMembersState,
        val info: MlsInfoState,
        val admin: MlsAdminState = MlsAdminState()
    )

    @OptIn(ExperimentalCoroutinesApi::class)
    private val remote = ids.flatMapLatest { id ->
        if (id == null) {
            flowOf(Remote(MlsTimelineState(), MlsMembersState(), MlsInfoState()))
        } else {
            combine(
                session.timeline(id.account, id.group),
                session.members(id.account, id.group),
                session.info(id.account, id.group),
                session.admin(id.account, id.group)
            ) { t, m, i, a ->
                Remote(t, m, i, a)
            }
        }
    }

    val state: StateFlow<ChatState> = combine(
        ids,
        remote,
        combine(local, groupAvatar, ownedAgentAnchors, cards.revision, cardSyncRevision, ::ScreenInputs)
    ) { ids, remote, inputs ->
        build(ids, remote, inputs.local, inputs.avatar.first, inputs.avatar.second, inputs.ownedAgents)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_MS), ChatState())

    private fun build(
        ids: Ids?,
        remote: Remote,
        local: Local,
        avatarPath: String?,
        avatarId: String?,
        ownedAgents: Set<String>
    ): ChatState {
        if (ids == null) return ChatState()
        val t = remote.timeline
        val surfaces = surfaces(ids.account, remote, local)
        val rows = surfaces.rows.toImmutableList()
        val now = clock()
        val limited = t.limitedUntil?.takeIf { it > now }
        val effectiveReadOnly = when {
            remote.info.group?.dissolved == true -> MlsReadOnly.DISSOLVED
            else -> t.readOnly
        }
        val readOnly = when (effectiveReadOnly) {
            MlsReadOnly.LEFT -> GroupReadOnly.LEFT
            MlsReadOnly.REMOVED -> GroupReadOnly.REMOVED
            MlsReadOnly.BANNED -> GroupReadOnly.BANNED
            MlsReadOnly.NOT_MEMBER -> GroupReadOnly.NOT_MEMBER
            MlsReadOnly.DISSOLVED -> GroupReadOnly.DISSOLVED
            null -> null
        }
        val dissolvedBy = remote.info.group?.takeIf {
            it.dissolved && it.closerReason != "closer_unverified"
        }?.owner?.display?.takeIf { it.isNotBlank() }
        val failure = t.failure
        val syncing = readOnly == null && (
            remote.info.group?.isSyncing == true ||
                failure?.isSyncingRefusal == true ||
                remote.info.failure?.isSyncingRefusal == true
            )
        val viewer = local.viewerKey?.let { key ->
            rows.asSequence()
                .filterIsInstance<MessageItem>()
                .flatMap { it.attachments.asSequence() }
                .firstOrNull { it.key == key && it.status == AttachmentStatus.READY && it.localPath != null }
        }
        val viewerPosition = viewer?.let { current ->
            val siblings = rows.asSequence()
                .filterIsInstance<MessageItem>()
                .firstOrNull { it.id == current.messageId }
                ?.attachments
                ?.filter { it.kind != AttachmentKind.FILE && it.status == AttachmentStatus.READY }
                .orEmpty()
            val pos = siblings.indexOfFirst { it.key == current.key }
            if (siblings.size > 1 && pos >= 0) ViewerPosition(pos + 1, siblings.size) else null
        }
        val canSend = readOnly == null && limited == null
        val activeMention = if (canSend) MlsMentionAutocomplete.activeQuery(local.draft, local.draftCursor) else null
        val mentionSheet = if (activeMention != null && local.mentionDismissedAt != activeMention.atIndex) {
            val candidates = remote.members.rows
                .filter { !it.isMe }
                .map { MentionRow(it.anchor, it.display, it.aiFlag) }
            val filtered = MlsMentionAutocomplete.filterCandidates(candidates, activeMention.query)
            if (filtered.isNotEmpty()) {
                MentionSheet(
                    filtered.toImmutableList(),
                    remote.members.loading,
                    remote.members.cursor != null && remote.members.failure == null
                )
            } else {
                null
            }
        } else {
            null
        }
        val reactorMap = LinkedHashMap<String, ReactorProfile>()
        val selfSet = linkedSetOf<String>()
        fun addSelfPrincipal(raw: String?) {
            val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return
            selfSet.add(trimmed)
            val bare = trimmed.removePrefix("principal-")
            if (bare.isNotEmpty()) {
                selfSet.add(bare)
                selfSet.add("principal-" + bare)
            }
        }
        addSelfPrincipal(ids.account)
        for (member in remote.members.rows) {
            if (member.isMe) {
                addSelfPrincipal(member.anchor)
            }
            val display = member.display?.trim()?.takeIf { it.isNotEmpty() }.orEmpty()
            val profile = ReactorProfile(display, member.aiFlag)
            reactorMap[member.anchor] = profile
            val bare = member.anchor.removePrefix("principal-")
            if (bare.isNotEmpty()) {
                reactorMap[bare] = profile
                reactorMap["principal-" + bare] = profile
            }
        }
        // Secondary devices share the account anchor across sibling MLS leaves (`own_post` / `reaction.mine`),
        // even when `group.members` marks only the first-admitted sibling leaf `is_me = true`.
        for (post in t.window.posts) {
            if (post.author?.isMe == true) addSelfPrincipal(post.author?.anchor)
            if (post.by?.isMe == true) addSelfPrincipal(post.by?.anchor)
            for (change in post.changes) {
                if (change.isMe) addSelfPrincipal(change.anchor)
            }
            for (rx in post.reactions) {
                if (rx.mine && rx.count == 1L && rx.by.size == 1) {
                    addSelfPrincipal(rx.by.first())
                }
            }
        }
        return ChatState(
            conversationId = ids.group,
            groupId = ids.group,
            title = ids.title?.let { UiText.Data(it) } ?: remote.info.group?.name?.let { UiText.Data(it) },
            peerAvatarPath = avatarPath,
            peerAvatarCacheKey = avatarId,
            reactorDirectory = reactorMap.toPersistentMap(),
            selfPrincipals = selfSet.toPersistentSet(),
            rows = rows,
            loading = t.loading,
            loaded = t.loaded,
            draft = local.draft,
            draftCursor = local.draftCursor.takeIf { it >= 0 },
            canSend = canSend,
            problem = when {
                failure != null && !failure.unavailable && !failure.isSyncingRefusal ->
                    if (failure.isBackpressure) {
                        uiText(org.ramflux.core.designsystem.R.string.failure_sync_busy)
                    } else {
                        UiText.Resource(R.string.group_chat_error_generic)
                    }
                local.attachmentError != null -> local.attachmentError
                else -> null
            },
            unavailable = if (failure?.unavailable == true) UiText.Resource(R.string.group_chat_error_unavailable) else null,
            composer = local.composer,
            actionTarget = local.actionTarget,
            selectedId = local.selectedId,
            // A read-only group shows its state line only, not the server note of a group it is no longer in.
            deliveryNotice = local.cardNotice ?: if (local.noticePending && remote.info.group != null && readOnly == null) {
                uiText(
                    R.string.group_chat_notice_host_ip,
                    remote.info.group?.hostNode?.let { UiText.Data(it) } ?: UiText.Resource(R.string.group_chat_host_unknown)
                )
            } else {
                null
            },
            hasOlder = t.window.hasOlder,
            loadingOlder = t.loadingOlder,
            viewer = viewer,
            viewerPosition = viewerPosition,
            mls = MlsChatUi(
                readOnly = readOnly,
                dissolvedBy = dissolvedBy,
                historyUnavailable = when {
                    readOnly == null || rows.isNotEmpty() -> null
                    readOnly == GroupReadOnly.NOT_MEMBER -> UiText.Resource(R.string.group_chat_history_unavailable_not_member)
                    else -> UiText.Resource(R.string.group_chat_history_unavailable)
                },
                limitedUntil = limited,
                refreshing = t.loading && t.loaded,
                trimmed = t.window.trimmedNewest,
                confirmDelete = local.deleteTarget != null,
                mention = mentionSheet,
                notice = listOfNotNull(
                    t.deleteFailure,
                    t.mutationNotice,
                    remote.admin.lastFailure?.takeIf { it.kind == MlsAdminKind.VOID }?.failure,
                    remote.admin.catchUp.skipFailure
                ).firstOrNull()?.let { noticeOf(it) },
                catchUp = surfaces.catchUp,
                banners = surfaces.banners.toImmutableList(),
                bannersMore = surfaces.more,
                admissionActions = surfaces.readOnly == null && remote.info.group != null,
                privacyEta = remote.info.group?.privacySendAfter?.takeIf { surfaces.readOnly == null && it > now },
                voidableRowId = surfaces.voidableRowId,
                voiding = (remote.admin.slot ?: remote.admin.pending?.action)?.kind == MlsAdminKind.VOID,
                confirmSkip = local.skipOpen && surfaces.catchUp is MlsCatchUpUi.Running,
                confirmVoid = local.voidTarget != null,
                confirmResetAgent = local.resetAgentTarget?.takeIf {
                    readOnly == null && (
                        remote.info.group?.let { group -> MlsAdminRules.isAdmin(group.myRole) } == true ||
                            it.first in ownedAgents
                        )
                }?.second,
                scrollTo = local.scrollTo,
                syncing = syncing
            )
        )
    }

    /** What the session state gives the chat besides the plain timeline: rows, the catch-up banner, the warning banners, the head commit. */
    private class Surfaces(
        val rows: List<TimelineItem>,
        val catchUp: MlsCatchUpUi?,
        val banners: List<MlsBannerUi>,
        val more: Int,
        val voidableRowId: String?,
        val readOnly: MlsReadOnly?,
        val placeholderId: String?
    )

    private fun surfaces(account: String?, remote: Remote, local: Local = Local()): Surfaces {
        val t = remote.timeline
        val admin = remote.admin
        val group = remote.info.group
        val readOnly = t.readOnly
        // A group that is read-only shows no banner, no catch-up, no hint action and no void entry (A16).
        val warnings = if (readOnly != null) emptyList() else MlsAdminRules.visibleWarnings(admin.warnings, group?.myRole)
        val undecryptable = warnings.filterIsInstance<MlsGroupWarning.Undecryptable>().firstOrNull()
        val cardStates = if (account == null) {
            emptyMap()
        } else {
            buildMap {
                for (post in t.window.posts) {
                    if (post.kind != MlsGroupPostKind.CARD || post.state == MlsGroupPostState.Deleted) continue
                    val ref = post.surfaceRef?.takeIf { it.isNotBlank() } ?: continue
                    cards.state(account, ref)?.let { put(ref, it) }
                }
            }
        }
        val rows = MlsGroupChatMapping.rows(
            t,
            admin.voided,
            undecryptable,
            isAdmin = group?.let { MlsAdminRules.isAdmin(it.myRole) } == true,
            downloads = local.downloads,
            downloading = local.downloading,
            failedDownloads = local.failedDownloads,
            cardStates = cardStates,
            cardStale = local.cardStale,
            cardImages = account?.let { cards.images(it) } ?: org.ramflux.data.cards.CardImageSource.None,
            transcriptOverrides = local.transcriptOverrides,
            collapsedTranscriptPostIds = local.collapsedTranscriptPostIds
        )
        val rejoin = warnings.filterIsInstance<MlsGroupWarning.RejoinNeeded>().firstOrNull()
        val record = admin.catchUp
        val catchUp = when {
            readOnly != null -> null
            record.state == MlsGroupCatchUp.REJOINING || rejoin != null -> MlsCatchUpUi.Rejoining(rejoin?.reason)
            record.skipping -> MlsCatchUpUi.Skipping
            record.state == MlsGroupCatchUp.RUNNING -> MlsCatchUpUi.Running(record.done, record.total)
            else -> null
        }
        // `rejoin_needed` is shown by the catch-up banner; the others are banners, most severe first, hidden ones left out.
        val shown = warnings.filterNot { it is MlsGroupWarning.RejoinNeeded || (MlsAdminRules.hideable(it) && it.key in admin.hidden) }
        val canVoid = group != null && readOnly == null && MlsAdminRules.isAdmin(group.myRole) && !admin.busy
        val head = if (canVoid) MlsAdminRules.headCommit(t.window, admin.voided) else null
        return Surfaces(
            rows,
            catchUp,
            shown.take(MAX_BANNERS).map { MlsBannerUi(it, MlsAdminRules.hideable(it)) },
            (shown.size - MAX_BANNERS).coerceAtLeast(0),
            head?.let { MlsGroupChatMapping.rowIdAt(rows, it) },
            readOnly,
            undecryptable?.fromLogSeq?.let { MlsGroupChatMapping.PLACEHOLDER + it }
        )
    }

    private fun noticeOf(failure: MlsFailure) = GroupDelivery(
        GroupDeliveryKind.NOT_SENT,
        if (failure.unavailable) GroupReason.UNAVAILABLE else MlsGroupChatMapping.reasonOf(failure.code),
        failure.detail
    )

    /** The app returned to the foreground with this chat open: fill the gap and pull from the host. */
    fun onForeground() {
        ids.value?.let {
            if (!latest.loading) session.onForeground(it.account, it.group)
            advanceReadIfAtTail(it, latest, latestInfo)
            retryUnopenedCards(it)
            rearmOfflineVoiceAutoDownloads(it)
        }
    }

    fun onAction(action: ChatAction) {
        val target = ids.value
        when (action) {
            is ChatAction.Load -> load(action)
            is ChatAction.Draft -> {
                target?.let { clearTransientMlsNotices(it) }
                val next = action.text.take(MAX_DRAFT)
                val nextCursor = if (action.cursor < 0) -1 else action.cursor.coerceIn(0, next.length)
                val cur = local.value
                val active = if (canSendNow()) MlsMentionAutocomplete.activeQuery(next, nextCursor) else null
                val nextDismissed = if (active != null && cur.mentionDismissedAt == active.atIndex) {
                    cur.mentionDismissedAt
                } else {
                    null
                }
                if (active != null && target != null && (!membersRequested || (loadedMembers.isEmpty() && !latestMembersLoading))) {
                    membersRequested = true
                    session.loadMembers(target.account, target.group)
                }
                local.value = cur.copy(
                    draft = next,
                    draftCursor = nextCursor,
                    mentionDismissedAt = nextDismissed,
                    attachmentError = null,
                    cardNotice = null
                )
            }
            ChatAction.Send -> send(target)
            is ChatAction.SendSticker -> sendSticker(target, action.packId, action.stickerId)
            is ChatAction.SendVoiceNote -> sendVoiceNote(target, action)
            is ChatAction.FetchVoiceNote -> fetchVoiceNote(target, action.key)
            is ChatAction.MarkVoicePlayed -> markVoicePlayed(target, action.messageId)
            is ChatAction.TranscribeVoiceNote -> transcribeVoiceNote(target, action.messageId, action.force)
            is ChatAction.ToggleVoiceTranscript -> toggleVoiceTranscript(action.messageId)
            is ChatAction.CopyVoiceTranscript -> copyVoiceTranscript(action.messageId)
            // A service row cannot be selected, except the head commit's row (its one action is "Undo this change").
            is ChatAction.Select -> if (rowOf(action.id)?.line == null || action.id == state.value.mls?.voidableRowId) {
                local.value = local.value.copy(selectedId = action.id)
            }
            ChatAction.Dismiss -> local.value = local.value.copy(selectedId = null)
            ChatAction.Reply -> local.value = local.value.let { cur ->
                if (cur.selectedId == null) {
                    cur.copy(composer = ComposerMode.REPLY, actionTarget = null, selectedId = null)
                } else {
                    val item = rowOf(cur.selectedId)
                    val post = postOf(cur.selectedId)
                    if (item != null && post != null && post.postId.isNotEmpty() && !item.deleted &&
                        item.line == null && item.delivery == null && item.groupDelivery == null
                    ) {
                        cur.copy(composer = ComposerMode.REPLY, actionTarget = cur.selectedId, selectedId = null)
                    } else {
                        cur.copy(selectedId = null)
                    }
                }
            }
            ChatAction.Edit -> local.value = local.value.let { cur ->
                val item = rowOf(cur.selectedId)
                val post = postOf(cur.selectedId)
                val existing = (item?.content as? UiText.Data)?.value
                if (item != null && post != null && post.postId.isNotEmpty() && item.own && !item.deleted &&
                    item.line == null && item.delivery == null && item.groupDelivery == null && existing != null
                ) {
                    cur.copy(
                        composer = ComposerMode.EDIT,
                        actionTarget = cur.selectedId,
                        draft = existing,
                        draftCursor = existing.length,
                        mentionDismissedAt = null,
                        selectedId = null
                    )
                } else {
                    cur.copy(selectedId = null)
                }
            }
            is ChatAction.React -> react(target, action.token, action.messageId)
            is ChatAction.SaveToNotepad -> saveToNotepad(target, action.messageId)
            ChatAction.CancelComposer -> local.value = local.value.let { cur ->
                val editing = cur.composer == ComposerMode.EDIT
                cur.copy(
                    composer = ComposerMode.SEND,
                    actionTarget = null,
                    draft = if (editing) "" else cur.draft,
                    draftCursor = if (editing) 0 else cur.draftCursor,
                    picked = if (editing) emptyMap() else cur.picked,
                    mentionDismissedAt = if (editing) null else cur.mentionDismissedAt
                )
            }
            ChatAction.Copy -> {
                val text = (rowOf(local.value.selectedId)?.content as? UiText.Data)?.value
                local.value = local.value.copy(selectedId = null)
                if (text != null) channel.send(ChatEvent.Copy(text))
            }
            ChatAction.DeleteForEveryone -> {
                val id = local.value.selectedId
                if (rowOf(id)?.deletable == true) local.value = local.value.copy(deleteTarget = id, selectedId = null)
            }
            ChatAction.ConfirmDelete -> confirmDelete(target)
            ChatAction.CancelDelete -> local.value = local.value.copy(deleteTarget = null)
            is ChatAction.Retry -> if (target != null && action.id.startsWith(MlsGroupChatMapping.LOCAL)) {
                session.retry(target.account, target.group, action.id.removePrefix(MlsGroupChatMapping.LOCAL))
            }
            is ChatAction.Discard -> if (target != null && action.id.startsWith(MlsGroupChatMapping.LOCAL)) {
                local.value = local.value.copy(selectedId = null)
                session.discard(target.account, target.group, action.id.removePrefix(MlsGroupChatMapping.LOCAL))
            }
            ChatAction.JumpToNewest -> target?.let { session.refreshGroup(it.account, it.group) }
            ChatAction.LoadOlder -> target?.let { session.loadOlder(it.account, it.group) }
            ChatAction.Refresh -> target?.let {
                // A refresh reloads a window that failed to load; reloadGroup already pulls from the host (once per 5 s).
                local.value = local.value.copy(cardNotice = null)
                if (!latest.loaded || latest.failure != null) {
                    session.reloadGroup(it.account, it.group)
                } else {
                    session.refreshGroup(it.account, it.group)
                }
                retryUnopenedCards(it)
                rearmOfflineVoiceAutoDownloads(it)
            }
            ChatAction.Resume -> target?.let {
                if ((!latest.loaded && !latest.loading) || latest.failure != null) {
                    session.reloadGroup(it.account, it.group)
                } else {
                    advanceReadIfAtTail(it, latest, latestInfo)
                }
            }
            is ChatAction.Shown -> if (target != null) {
                shownLogSeq(action.id)?.let { slot ->
                    if (slot > lastShownLogSeq) lastShownLogSeq = slot
                    val newestVisible = newestVisibleLogSeq(latest.window)
                    val atNewest = !latest.window.trimmedNewest &&
                        latest.window.gapAfter == null &&
                        (newestVisible == 0L || slot >= newestVisible)
                    val markSeq = if (atNewest) maxOf(slot, latest.window.newest, latestInfo.group?.lastLogSeq ?: 0L) else slot
                    session.markRead(target.account, target.group, markSeq)
                }
            }
            ChatAction.MlsSkip -> if (state.value.mls?.catchUp is MlsCatchUpUi.Running) local.value = local.value.copy(skipOpen = true)
            ChatAction.MlsCancelSkip -> local.value = local.value.copy(skipOpen = false)
            // The skip dialog's confirm is the only caller of `group.catch_up{skip: true}` (A3).
            ChatAction.MlsConfirmSkip -> {
                local.value = local.value.copy(skipOpen = false)
                if (target != null) session.skipCatchUp(target.account, target.group)
            }
            is ChatAction.MlsHideBanner -> if (target != null) session.hideWarning(target.account, target.group, action.code)
            ChatAction.MlsShowUndecryptable -> showUndecryptable(target)
            is ChatAction.MlsUndo -> askVoid(action.rowId)
            ChatAction.MlsCancelUndo -> local.value = local.value.copy(voidTarget = null)
            // The void confirmation's confirm is the only caller of `group.void` (A1). The session checks the head commit again.
            ChatAction.MlsConfirmUndo -> {
                val slot = local.value.voidTarget
                local.value = local.value.copy(voidTarget = null)
                if (target != null && slot != null) session.voidCommit(target.account, target.group, slot)
            }
            ChatAction.MlsOpenInvite -> channel.send(ChatEvent.MlsInvite)
            ChatAction.MlsOpenAlerts -> channel.send(ChatEvent.MlsAlerts)
            is ChatAction.MlsResetAgent -> if (canResetAgent(action.anchor)) {
                local.value = local.value.copy(resetAgentTarget = action.anchor to action.name)
            }
            ChatAction.MlsCancelResetAgent -> local.value = local.value.copy(resetAgentTarget = null)
            ChatAction.MlsConfirmResetAgent -> {
                val chosen = local.value.resetAgentTarget
                local.value = local.value.copy(resetAgentTarget = null)
                if (target != null && chosen != null && canResetAgent(chosen.first)) {
                    viewModelScope.launch { session.resetGroupAgent(target.account, target.group, chosen.first) }
                }
            }
            is ChatAction.StopAgentTurn -> {
                val anchor = action.agentAnchor
                if (target != null && !anchor.isNullOrBlank()) {
                    viewModelScope.launch { agents.stopTurn(target.account, anchor, target.group, action.turnId) }
                }
            }
            ChatAction.MentionMore -> target?.let { session.loadMoreMembers(it.account, it.group) }
            ChatAction.MentionClose -> {
                val cur = local.value
                val active = MlsMentionAutocomplete.activeQuery(cur.draft, cur.draftCursor)
                local.value = cur.copy(mentionDismissedAt = active?.atIndex)
            }
            is ChatAction.MentionPick -> pick(action.anchor, action.fallbackDisplay)
            is ChatAction.Pick -> if (target != null && state.value.canSend) channel.send(ChatEvent.Pick(action.source))
            is ChatAction.OpenAttachment -> openAttachment(target, action.key)
            ChatAction.CloseViewer -> local.value = local.value.copy(viewerKey = null, pendingViewerKey = null)
            is ChatAction.ViewerStep -> stepViewer(action.delta)
            is ChatAction.SaveAttachment -> handOverAttachment(action.key, FileUse.SAVE)
            is ChatAction.ShareAttachment -> handOverAttachment(action.key, FileUse.SHARE)
            is ChatAction.OpenElsewhere -> handOverAttachment(action.key, FileUse.OPEN)
            is ChatAction.CardInteract -> cardInteract(target, action)
            is ChatAction.CardAnswer -> cardAnswer(target, action)
            is ChatAction.CardShow -> cardShow(target, action.ref)
            is ChatAction.CardResync -> cardResync(target, action.ref)
            is ChatAction.CardAppearance -> cardLookChanged(target, action.locale, action.dark)
            ChatAction.Back -> {
                target?.let { clearTransientMlsNotices(it) }
                channel.send(ChatEvent.Back)
            }
            ChatAction.Details -> channel.send(ChatEvent.Details)
            else -> Unit
        }
    }

    private val attachmentSendMutex = Mutex()

    private fun canSendNow(): Boolean {
        val effectiveReadOnly = if (latestInfo.group?.dissolved == true) MlsReadOnly.DISSOLVED else latest.readOnly
        val limited = latest.limitedUntil?.takeIf { it > clock() }
        return effectiveReadOnly == null && limited == null
    }

    /** Uploads a picked file via `attachment.prepare.*` (`kind: "group"`) and sends it via `group.send {prepares}`. */
    fun sendPickedAttachment(fileName: String, mime: String, bytes: ByteArray) {
        if (ids.value == null || !canSendNow()) return
        val cur = local.value
        val prevDraft = cur.draft
        val prevCursor = cur.draftCursor
        val prevPicked = cur.picked
        val caption = prevDraft.trim().takeIf { it.isNotEmpty() }
        val mentions = if (caption != null) MlsMentionAutocomplete.extractMentionedAnchors(caption, prevPicked) else emptyList()
        local.value = cur.copy(draft = "", draftCursor = 0, picked = emptyMap(), mentionDismissedAt = null, attachmentError = null)
        viewModelScope.launch {
            sendPickedAttachmentInternal(
                fileName = fileName,
                mime = mime,
                bytes = bytes,
                caption = caption,
                mentions = mentions,
                prevDraft = prevDraft,
                prevCursor = prevCursor,
                prevPicked = prevPicked
            )
        }
    }

    /** Sequentially uploads and sends one picked file under [attachmentSendMutex] so multi-file bursts never race. */
    suspend fun sendPickedAttachmentAwait(fileName: String, mime: String, bytes: ByteArray) {
        if (ids.value == null || !canSendNow()) return
        val cur = local.value
        val prevDraft = cur.draft
        val prevCursor = cur.draftCursor
        val prevPicked = cur.picked
        val caption = prevDraft.trim().takeIf { it.isNotEmpty() }
        val mentions = if (caption != null) MlsMentionAutocomplete.extractMentionedAnchors(caption, prevPicked) else emptyList()
        if (caption != null || cur.attachmentError != null) {
            local.value = cur.copy(
                draft = "",
                draftCursor = 0,
                picked = emptyMap(),
                mentionDismissedAt = null,
                attachmentError = null
            )
        }
        sendPickedAttachmentInternal(
            fileName = fileName,
            mime = mime,
            bytes = bytes,
            caption = caption,
            mentions = mentions,
            prevDraft = prevDraft,
            prevCursor = prevCursor,
            prevPicked = prevPicked
        )
    }

    private suspend fun sendPickedAttachmentInternal(
        fileName: String,
        mime: String,
        bytes: ByteArray,
        caption: String?,
        mentions: List<String>,
        prevDraft: String,
        prevCursor: Int,
        prevPicked: Map<String, String>
    ) = attachmentSendMutex.withLock {
        val target = ids.value ?: return@withLock
        if (!canSendNow()) return@withLock
        when (val res = session.sendAttachment(target.account, target.group, fileName, mime, bytes, caption, mentions)) {
            is ClientResult.Ready -> clearTransientMlsNotices(target)
            is ClientResult.Failed -> if (ids.value == target) {
                val now = local.value
                local.value = now.copy(
                    draft = now.draft.ifEmpty { prevDraft },
                    draftCursor = if (now.draft.isEmpty()) prevCursor else now.draftCursor,
                    picked = if (now.draft.isEmpty()) prevPicked else now.picked,
                    attachmentError = failureSentence(res.problem.code, res.problem.statusName, res.problem.check)
                )
            }
            is ClientResult.Unavailable -> if (ids.value == target) {
                val now = local.value
                local.value = now.copy(
                    draft = now.draft.ifEmpty { prevDraft },
                    draftCursor = if (now.draft.isEmpty()) prevCursor else now.draftCursor,
                    picked = if (now.draft.isEmpty()) prevPicked else now.picked,
                    attachmentError = UiText.Resource(R.string.group_chat_error_unavailable)
                )
            }
        }
    }

    /** Stages a bundled static WebP sticker directly (bypassing MediaNormalizer) and sends it via `group.send`. */
    private fun sendSticker(target: Ids?, packId: String, stickerId: String) {
        if (target == null || !canSendNow()) return
        local.value = local.value.copy(attachmentError = null)
        viewModelScope.launch {
            val staged = stager.sticker(target.account, packId, stickerId)
            if (staged == null) {
                if (ids.value == target) {
                    local.value = local.value.copy(attachmentError = UiText.Resource(R.string.chat_sticker_send_failed))
                }
                return@launch
            }
            val bytes = try {
                withContext(Dispatchers.IO) { staged.file.readBytes() }
            } catch (_: Exception) {
                null
            } finally {
                withContext(Dispatchers.IO) { staged.file.delete() }
            }
            if (bytes == null || bytes.isEmpty()) {
                if (ids.value == target) {
                    local.value = local.value.copy(attachmentError = UiText.Resource(R.string.chat_sticker_send_failed))
                }
                return@launch
            }
            when (
                val res = session.sendAttachment(
                    account = target.account,
                    groupId = target.group,
                    fileName = staged.fileName,
                    mime = staged.mime,
                    bytes = bytes,
                    caption = null,
                    width = staged.width,
                    height = staged.height,
                    animated = staged.animated,
                    thumbnail = staged.thumbnail
                )
            ) {
                is ClientResult.Ready -> clearTransientMlsNotices(target)
                is ClientResult.Failed -> if (ids.value == target) {
                    local.value = local.value.copy(
                        attachmentError = failureSentence(res.problem.code, res.problem.statusName, res.problem.check)
                    )
                }
                is ClientResult.Unavailable -> if (ids.value == target) {
                    local.value = local.value.copy(attachmentError = UiText.Resource(R.string.group_chat_error_unavailable))
                }
            }
        }
    }

    /** Sends a recorded `.m4a` voice note via `attachment.prepare.*` (`voice_note: true`, `duration_ms`, `waveform`) and `group.send`. */
    private fun sendVoiceNote(target: Ids?, action: ChatAction.SendVoiceNote) {
        val file = File(action.path)
        if (target == null || !canSendNow() || action.durationMs < org.ramflux.data.VoiceNoteSpec.MIN_DURATION_MS) {
            viewModelScope.launch(Dispatchers.IO) { file.delete() }
            return
        }
        val cur = local.value
        val replyTo = if (cur.composer == ComposerMode.REPLY) postIdOf(cur.actionTarget) else null
        local.value = cur.copy(
            composer = if (cur.composer == ComposerMode.REPLY) ComposerMode.SEND else cur.composer,
            actionTarget = if (cur.composer == ComposerMode.REPLY) null else cur.actionTarget,
            attachmentError = null
        )
        viewModelScope.launch {
            val bytes = try {
                withContext(Dispatchers.IO) { file.takeIf { it.isFile && it.length() > 0L }?.readBytes() }
            } catch (_: Exception) {
                null
            } finally {
                withContext(Dispatchers.IO) { file.delete() }
            }
            if (bytes == null || bytes.isEmpty()) {
                if (ids.value == target) {
                    local.value = local.value.copy(attachmentError = UiText.Resource(R.string.group_chat_attachment_read_failed))
                }
                return@launch
            }
            attachmentSendMutex.withLock {
                if (ids.value != target || !canSendNow()) return@withLock
                val waveform = org.ramflux.data.VoiceNoteSpec.sanitizeWireWaveform(action.waveform)
                when (
                    val res = session.sendAttachment(
                        account = target.account,
                        groupId = target.group,
                        fileName = action.fileName,
                        mime = action.mime,
                        bytes = bytes,
                        caption = null,
                        replyTo = replyTo,
                        durationMs = action.durationMs,
                        voiceNote = true,
                        waveform = waveform
                    )
                ) {
                    is ClientResult.Ready -> clearTransientMlsNotices(target)
                    is ClientResult.Failed -> if (ids.value == target) {
                        local.value = local.value.copy(
                            attachmentError = failureSentence(res.problem.code, res.problem.statusName, res.problem.check)
                        )
                    }
                    is ClientResult.Unavailable -> if (ids.value == target) {
                        local.value = local.value.copy(attachmentError = UiText.Resource(R.string.group_chat_error_unavailable))
                    }
                }
            }
        }
    }

    /** Downloads a voice note into app-private storage for inline bubble playback without opening any external viewer. */
    private fun fetchVoiceNote(target: Ids?, key: String) {
        if (target == null) return
        val rowId = key.substringBeforeLast('/', "")
        val index = key.substringAfterLast('/', "").toIntOrNull() ?: return
        val post = postOf(rowId) ?: return
        val att = post.attachments.getOrNull(index) ?: return
        if (post.postId.isEmpty() || key in local.value.downloading) return
        val cachedNow = local.value.downloads[key]
        if (att.expired && cachedNow == null) {
            viewModelScope.launch {
                val diskCached = withContext(Dispatchers.IO) {
                    session.cachedAttachment(
                        account = target.account,
                        groupId = target.group,
                        postId = post.postId,
                        index = index,
                        fileName = att.name,
                        mime = att.mime,
                        expectedSize = att.size.takeIf { it > 0L },
                        voiceNote = true
                    )
                }
                if (ids.value == target && diskCached != null) {
                    val cur = local.value
                    local.value = cur.copy(
                        downloads = cur.downloads + (key to diskCached),
                        failedDownloads = cur.failedDownloads - key
                    )
                }
            }
            return
        }
        if (cachedNow == null) {
            val cur = local.value
            local.value = cur.copy(
                downloading = cur.downloading + key,
                failedDownloads = cur.failedDownloads - key,
                attachmentError = null
            )
        }
        viewModelScope.launch {
            val existing = local.value.downloads[key]
            if (existing != null) {
                val verifiedExisting = withContext(Dispatchers.IO) {
                    session.cachedAttachment(
                        account = target.account,
                        groupId = target.group,
                        postId = post.postId,
                        index = index,
                        fileName = att.name,
                        mime = att.mime,
                        expectedSize = att.size.takeIf { it > 0L },
                        voiceNote = true
                    ) ?: existing.takeIf { File(it).isFile }
                }
                if (ids.value != target) return@launch
                if (verifiedExisting != null) {
                    val cur = local.value
                    local.value = cur.copy(
                        downloading = cur.downloading - key,
                        downloads = cur.downloads + (key to verifiedExisting),
                        failedDownloads = cur.failedDownloads - key
                    )
                    return@launch
                }
                if (att.expired) {
                    val cur = local.value
                    local.value = cur.copy(
                        downloading = cur.downloading - key,
                        downloads = cur.downloads - key,
                        failedDownloads = cur.failedDownloads + (key to "expired")
                    )
                    return@launch
                }
                val cur = local.value
                local.value = cur.copy(
                    downloads = cur.downloads - key,
                    downloading = cur.downloading + key,
                    failedDownloads = cur.failedDownloads - key,
                    attachmentError = null
                )
            }
            val res = try {
                session.downloadAttachment(
                    account = target.account,
                    groupId = target.group,
                    postId = post.postId,
                    index = index,
                    fileName = att.name,
                    mime = att.mime,
                    expectedSize = att.size.takeIf { it > 0L },
                    voiceNote = true
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (ids.value == target) {
                    val cur = local.value
                    local.value = cur.copy(
                        downloading = cur.downloading - key,
                        failedDownloads = cur.failedDownloads + (key to "read_failed"),
                        attachmentError = UiText.Resource(R.string.group_chat_attachment_read_failed)
                    )
                }
                return@launch
            }
            if (ids.value != target) return@launch
            when (res) {
                is ClientResult.Ready -> {
                    val verified = withContext(Dispatchers.IO) { res.value.takeIf { File(it).isFile } }
                    if (ids.value != target) return@launch
                    val cur = local.value
                    if (verified != null) {
                        local.value = cur.copy(
                            downloading = cur.downloading - key,
                            downloads = cur.downloads + (key to verified),
                            failedDownloads = cur.failedDownloads - key,
                            attachmentError = null
                        )
                    } else {
                        local.value = cur.copy(
                            downloading = cur.downloading - key,
                            failedDownloads = cur.failedDownloads + (key to "read_failed"),
                            attachmentError = UiText.Resource(R.string.group_chat_attachment_read_failed)
                        )
                    }
                }
                is ClientResult.Failed -> {
                    val code = org.ramflux.data.MediaRefusals.code(res.problem)
                        ?: res.problem.statusName
                        ?: res.problem.check
                        ?: "failed"
                    val cur = local.value
                    val inlineHandled = isOfflineVoiceErrorCode(code) || isExpiredVoiceErrorCode(code)
                    local.value = cur.copy(
                        downloading = cur.downloading - key,
                        failedDownloads = cur.failedDownloads + (key to code),
                        attachmentError = if (inlineHandled) {
                            cur.attachmentError
                        } else {
                            failureSentence(res.problem.code, res.problem.statusName, res.problem.check)
                        }
                    )
                }
                is ClientResult.Unavailable -> {
                    val cur = local.value
                    local.value = cur.copy(
                        downloading = cur.downloading - key,
                        failedDownloads = cur.failedDownloads + (key to "unavailable")
                    )
                }
            }
        }
    }

    private fun markVoicePlayed(target: Ids?, rowId: String) {
        if (target == null) return
        val post = postOf(rowId) ?: return
        if (post.author?.isMe == true || post.postId.isEmpty()) return
        viewModelScope.launch { session.markVoicePlayed(target.account, target.group, post.postId) }
    }

    private fun resolveVoicePost(rowOrPostId: String): MlsGroupPost? {
        return postOf(rowOrPostId) ?: latest.window.posts.firstOrNull { it.postId == rowOrPostId }
    }

    private fun transcribeVoiceNote(target: Ids?, rowOrPostId: String, force: Boolean) {
        if (local.value.selectedId != null) {
            local.value = local.value.copy(selectedId = null)
        }
        if (target == null) return
        val post = resolveVoicePost(rowOrPostId) ?: return
        val postId = post.postId.takeIf { it.isNotEmpty() } ?: return
        if (post.state == MlsGroupPostState.Deleted || post.attachments.none { it.voiceNote }) return
        val cur = local.value
        val existingState = cur.transcriptOverrides[postId]
            ?: latest.transcriptStates[postId]
            ?: post.voiceTranscript?.toUiState()
            ?: post.attachments.firstNotNullOfOrNull { if (it.voiceNote) it.voiceTranscript else null }?.toUiState()
            ?: VoiceTranscriptUiState.Idle
        if (!force && existingState is VoiceTranscriptUiState.Ready) {
            if (postId in cur.collapsedTranscriptPostIds) {
                local.value = cur.copy(collapsedTranscriptPostIds = cur.collapsedTranscriptPostIds - postId)
            }
            return
        }
        if (!force && transcribeJobs[postId]?.isActive == true) return
        transcribeJobs.remove(postId)?.cancel()
        local.value = cur.copy(
            transcriptOverrides = cur.transcriptOverrides + (postId to VoiceTranscriptUiState.Loading(null)),
            collapsedTranscriptPostIds = cur.collapsedTranscriptPostIds - postId
        )
        val localeTag = cardLook.locale.ifBlank { java.util.Locale.getDefault().toLanguageTag() }
        val jobSlot = arrayOfNulls<Job>(1)
        val job = viewModelScope.launch {
            try {
                val voiceIdx = post.attachments.indexOfFirst { it.voiceNote }.takeIf { it >= 0 } ?: 0
                val voiceKey = MlsGroupChatMapping.POSTED + post.logSeq + "/" + voiceIdx
                val cachedVoicePath = local.value.downloads[voiceKey]
                val res = session.transcribeVoiceNote(
                    account = target.account,
                    groupId = target.group,
                    postId = postId,
                    uiLocale = localeTag,
                    languageHint = "auto",
                    force = force,
                    localAudioPath = cachedVoicePath
                )
                if (ids.value != target) return@launch
                val settled = when (res) {
                    is ClientResult.Ready -> res.value.toUiState()
                    is ClientResult.Failed -> VoiceTranscriptUiState.Failed(
                        org.ramflux.data.MediaRefusals.code(res.problem)
                            ?: res.problem.statusName
                            ?: res.problem.check
                            ?: "transcribe_failed"
                    )
                    is ClientResult.Unavailable ->
                        VoiceTranscriptUiState.Failed(res.reason.name.lowercase(java.util.Locale.ROOT))
                }
                val now = local.value
                local.value = now.copy(transcriptOverrides = now.transcriptOverrides + (postId to settled))
            } finally {
                val self = jobSlot[0]
                if (self != null && transcribeJobs[postId] === self) {
                    transcribeJobs.remove(postId)
                }
            }
        }
        if (job.isActive) {
            jobSlot[0] = job
            transcribeJobs[postId] = job
        }
    }

    private fun toggleVoiceTranscript(rowOrPostId: String) {
        if (local.value.selectedId != null) {
            local.value = local.value.copy(selectedId = null)
        }
        val post = resolveVoicePost(rowOrPostId) ?: return
        val postId = post.postId.takeIf { it.isNotEmpty() } ?: return
        val cur = local.value
        val existingState = cur.transcriptOverrides[postId]
            ?: latest.transcriptStates[postId]
            ?: post.voiceTranscript?.toUiState()
            ?: post.attachments.firstNotNullOfOrNull { if (it.voiceNote) it.voiceTranscript else null }?.toUiState()
        if (existingState !is VoiceTranscriptUiState.Ready) return
        val nextCollapsed = if (postId in cur.collapsedTranscriptPostIds) {
            cur.collapsedTranscriptPostIds - postId
        } else {
            cur.collapsedTranscriptPostIds + postId
        }
        local.value = cur.copy(collapsedTranscriptPostIds = nextCollapsed)
    }

    private fun copyVoiceTranscript(rowOrPostId: String) {
        if (local.value.selectedId != null) {
            local.value = local.value.copy(selectedId = null)
        }
        val item = rowOf(rowOrPostId)
        val ready = (item?.voiceTranscript as? VoiceTranscriptUiState.Ready)
            ?: resolveVoicePost(rowOrPostId)?.let { post ->
                (
                    local.value.transcriptOverrides[post.postId]
                        ?: latest.transcriptStates[post.postId]
                        ?: post.voiceTranscript?.toUiState()
                        ?: post.attachments.firstNotNullOfOrNull { if (it.voiceNote) it.voiceTranscript else null }?.toUiState()
                    ) as? VoiceTranscriptUiState.Ready
            }
            ?: return
        if (ready.text.isNotBlank()) {
            channel.send(ChatEvent.Copy(ready.text))
        }
    }

    /** Reports that a picked attachment exceeded the local group attachment size limit. */
    fun reportAttachmentTooLarge() {
        local.value = local.value.copy(attachmentError = UiText.Resource(R.string.group_chat_attachment_too_large))
    }

    /** Reports that a picked attachment could not be read from device storage. */
    fun reportAttachmentReadFailed() {
        local.value = local.value.copy(attachmentError = UiText.Resource(R.string.group_chat_attachment_read_failed))
    }

    private fun openAttachment(target: Ids?, key: String) {
        if (target == null) return
        val rowId = key.substringBeforeLast('/', "")
        val index = key.substringAfterLast('/', "").toIntOrNull() ?: return
        val post = postOf(rowId) ?: return
        val att = post.attachments.getOrNull(index) ?: return
        if (att.expired) return
        if (att.voiceNote) {
            fetchVoiceNote(target, key)
            return
        }
        val sticker = StickerGuard.isStickerMessage(
            text = post.text,
            attachmentCount = post.attachments.size,
            fileName = att.name,
            mimeType = att.mime,
            width = att.width,
            height = att.height,
            sizeBytes = att.size
        )
        val visual = isVisualAttachment(att.mime, att.name)
        viewModelScope.launch {
            val existing = local.value.downloads[key]
            if (existing != null) {
                val exists = withContext(Dispatchers.IO) { File(existing).isFile }
                if (ids.value != target) return@launch
                if (exists) {
                    local.value = local.value.copy(attachmentError = null)
                    if (!sticker) {
                        if (visual) {
                            local.value = local.value.copy(viewerKey = key, pendingViewerKey = null)
                        } else {
                            channel.send(ChatEvent.File(existing, att.mime, att.name, FileUse.OPEN))
                        }
                    }
                    return@launch
                }
                local.value = local.value.copy(downloads = local.value.downloads - key)
            }
            if (post.postId.isEmpty()) {
                local.value = local.value.copy(attachmentError = UiText.Resource(R.string.group_chat_attachment_read_failed))
                return@launch
            }
            if (key in local.value.downloading) {
                if (!sticker && visual) local.value = local.value.copy(pendingViewerKey = key)
                return@launch
            }
            local.value = local.value.copy(
                downloading = local.value.downloading + key,
                pendingViewerKey = if (!sticker && visual) key else local.value.pendingViewerKey,
                attachmentError = null
            )
            val res = try {
                session.downloadAttachment(
                    account = target.account,
                    groupId = target.group,
                    postId = post.postId,
                    index = index,
                    fileName = att.name,
                    mime = att.mime,
                    expectedSize = att.size.takeIf { it > 0L }
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (ids.value == target) {
                    val cur = local.value
                    local.value = cur.copy(
                        downloading = cur.downloading - key,
                        pendingViewerKey = if (cur.pendingViewerKey == key) null else cur.pendingViewerKey,
                        attachmentError = UiText.Resource(R.string.group_chat_attachment_read_failed)
                    )
                }
                return@launch
            }
            if (ids.value != target) return@launch
            when (res) {
                is ClientResult.Ready -> {
                    val verified = withContext(Dispatchers.IO) { res.value.takeIf { File(it).isFile } }
                    if (ids.value != target) return@launch
                    val cur = local.value
                    if (verified != null) {
                        val autoOpen = !sticker && visual && cur.pendingViewerKey == key
                        local.value = cur.copy(
                            downloading = cur.downloading - key,
                            downloads = cur.downloads + (key to verified),
                            viewerKey = if (autoOpen) key else cur.viewerKey,
                            pendingViewerKey = if (cur.pendingViewerKey == key) null else cur.pendingViewerKey,
                            attachmentError = null
                        )
                    } else {
                        local.value = cur.copy(
                            downloading = cur.downloading - key,
                            pendingViewerKey = if (cur.pendingViewerKey == key) null else cur.pendingViewerKey,
                            attachmentError = UiText.Resource(R.string.group_chat_attachment_read_failed)
                        )
                    }
                }
                is ClientResult.Failed -> {
                    val cur = local.value
                    local.value = cur.copy(
                        downloading = cur.downloading - key,
                        pendingViewerKey = if (cur.pendingViewerKey == key) null else cur.pendingViewerKey,
                        attachmentError = failureSentence(res.problem.code, res.problem.statusName, res.problem.check)
                    )
                }
                is ClientResult.Unavailable -> {
                    val cur = local.value
                    local.value = cur.copy(
                        downloading = cur.downloading - key,
                        pendingViewerKey = if (cur.pendingViewerKey == key) null else cur.pendingViewerKey,
                        attachmentError = UiText.Resource(R.string.group_chat_error_unavailable)
                    )
                }
            }
        }
    }

    private fun handOverAttachment(key: String, use: FileUse) {
        val target = ids.value ?: return
        val item = state.value.rows.asSequence()
            .filterIsInstance<MessageItem>()
            .flatMap { it.attachments.asSequence() }
            .firstOrNull { it.key == key && it.status == AttachmentStatus.READY }
            ?: return
        val path = item.localPath ?: return
        viewModelScope.launch {
            val exists = withContext(Dispatchers.IO) { File(path).isFile }
            if (ids.value != target) return@launch
            if (exists) {
                local.value = local.value.copy(attachmentError = null)
                channel.send(ChatEvent.File(path, item.mime, item.fileName, use))
            } else {
                val cur = local.value
                local.value = cur.copy(
                    downloads = cur.downloads - key,
                    viewerKey = if (cur.viewerKey == key) null else cur.viewerKey,
                    attachmentError = UiText.Resource(R.string.group_chat_attachment_read_failed)
                )
            }
        }
    }

    private fun stepViewer(delta: Int) {
        val currentKey = local.value.viewerKey ?: return
        val rowId = currentKey.substringBeforeLast('/', "")
        val siblings = state.value.rows.asSequence()
            .filterIsInstance<MessageItem>()
            .firstOrNull { it.id == rowId }
            ?.attachments
            ?.filter { it.kind != AttachmentKind.FILE && it.status == AttachmentStatus.READY && it.localPath != null }
            .orEmpty()
        if (siblings.size <= 1) return
        val index = siblings.indexOfFirst { it.key == currentKey }
        if (index < 0) return
        val next = (index + delta).coerceIn(0, siblings.lastIndex)
        local.value = local.value.copy(viewerKey = siblings[next].key)
    }

    private fun isVisualAttachment(mime: String, fileName: String): Boolean {
        val kind = org.ramflux.data.MediaAttachment.kindOf(mime, fileName)
        return kind != org.ramflux.data.MediaKind.FILE || mime.lowercase().startsWith("image/")
    }

    /** "Undo this change": the head commit's row, or the log position `head_commit_rejected` names (`h<log_seq>`). */
    private fun askVoid(rowId: String) {
        val slot = MlsGroupChatMapping.slotOf(rowId) ?: return
        val now = state.value
        val rejected = latestAdmin.warnings.items.values.any { it is MlsGroupWarning.HeadCommitRejected && it.logSeq == slot }
        val head = now.mls?.voidableRowId?.let { MlsGroupChatMapping.slotOf(it) }
        val allowed = latestInfoAdmin && now.mls?.readOnly == null && (slot == head || rejected)
        local.value = local.value.copy(selectedId = null, voidTarget = if (allowed) slot else null)
    }

    /** "Show": scrolls to the placeholder row; while older rows are missing they load by the M2 paging path, one page at a time. */
    private fun showUndecryptable(target: Ids?) {
        if (target == null) return
        local.value = local.value.copy(showPending = true, showPages = 0)
        followShow(target)
    }

    private fun followShow(target: Ids) {
        val current = local.value
        if (!current.showPending) return
        val placeholder = surfaces(target.account, Remote(latest, MlsMembersState(), latestInfo, latestAdmin)).placeholderId
        val loaded = placeholder != null && state.value.rows.any { it.id == placeholder }
        when {
            loaded -> local.value = current.copy(
                showPending = false,
                scrollTo = MlsScrollTarget(placeholder.orEmpty(), (current.scrollTo?.nonce ?: 0) + 1)
            )
            latest.window.hasOlder && !latest.loadingOlder && current.showPages < SHOW_PAGES -> {
                local.value = current.copy(showPages = current.showPages + 1)
                session.loadOlder(target.account, target.group)
            }
            !latest.window.hasOlder || current.showPages >= SHOW_PAGES -> local.value = current.copy(showPending = false)
        }
    }

    private fun load(action: ChatAction.Load) {
        val group = (action.groupId ?: action.conversationId).removePrefix(MLS_PREFIX)
        val next = Ids(action.accountId, group, action.title)
        if (ids.value == next) return
        cardSyncJob?.cancel()
        cardSyncJob = null
        transientNoticeJob?.cancel()
        transientNoticeJob = null
        lockWatch?.cancel()
        avatarWatch?.cancel()
        ownedAgentsJob?.cancel()
        ownedAgentsLoaded = false
        groupAvatar.value = null to null
        ownedAgentAnchors.value = emptySet()
        channel.reopened()
        local.value = Local()
        membersRequested = false
        latestMembersLoading = false
        lastShownLogSeq = 0L
        autoDownloadAttempted.clear()
        cacheProbed.clear()
        cardOpenAttempted.clear()
        cardQueue.clear()
        inputNoticeAt.clear()
        transcribeJobs.values.forEach { it.cancel() }
        transcribeJobs.clear()
        ids.value = next
        // The app lock engaged or the account went away: every dialog, sheet and draft of this chat is dropped and the chat closes
        // (a chat not on screen keeps no Back, so it does not close at once when opened again after the unlock).
        lockWatch = viewModelScope.launch {
            session.epoch(action.accountId).drop(1).collect {
                avatarWatch?.cancel()
                ownedAgentsJob?.cancel()
                ownedAgentsLoaded = false
                cardSyncJob?.cancel()
                cardSyncJob = null
                transientNoticeJob?.cancel()
                transientNoticeJob = null
                groupAvatar.value = null to null
                ownedAgentAnchors.value = emptySet()
                membersRequested = false
                latestMembersLoading = false
                lastShownLogSeq = 0L
                autoDownloadAttempted.clear()
                cacheProbed.clear()
                cardOpenAttempted.clear()
                cardQueue.clear()
                inputNoticeAt.clear()
                transcribeJobs.values.forEach { it.cancel() }
                transcribeJobs.clear()
                local.value = Local()
                ids.value = null
                channel.lockBack(ChatEvent.Back)
            }
        }
        avatarWatch = viewModelScope.launch {
            var loadedId: String? = null
            session.info(action.accountId, group).collect { info ->
                val avatarId = info.group?.avatar?.avatarId
                if (avatarId == null) {
                    loadedId = null
                    groupAvatar.value = null to null
                } else if (info.avatarPath != null && info.avatarId == avatarId) {
                    loadedId = avatarId
                    groupAvatar.value = info.avatarPath to avatarId
                } else if (avatarId != loadedId) {
                    loadedId = avatarId
                    groupAvatar.value = null to avatarId
                    val file = (session.loadAvatar(action.accountId, group) as? ClientResult.Ready)?.value
                    if (ids.value?.account == action.accountId && ids.value?.group == group && loadedId == avatarId) {
                        groupAvatar.value = file?.path to (file?.avatar?.avatarId ?: avatarId)
                    }
                }
            }
        }
        session.watch(action.accountId)
        session.openGroup(action.accountId, group)
        membersRequested = true
        session.loadMembers(action.accountId, group)
        // The one-time host notice: once per account and group, shown as a note above the composer.
        if (!notices.hostIpSeen(action.accountId, group)) {
            notices.markHostIpSeen(action.accountId, group)
            local.value = local.value.copy(noticePending = true)
        }
    }

    private fun rowOf(id: String?): MessageItem? = state.value.rows.firstOrNull { it.id == id } as? MessageItem

    private fun send(target: Ids?) {
        val current = local.value
        val text = current.draft.trim()
        val chat = state.value
        if (target == null || text.isEmpty() || !chat.canSend) return
        if (current.composer == ComposerMode.EDIT) {
            val post = postOf(current.actionTarget)
            if (post != null && post.postId.isNotEmpty()) {
                viewModelScope.launch {
                    session.editPost(target.account, target.group, post.postId, text, post.revision)
                }
            }
            local.value = current.copy(
                draft = "",
                draftCursor = 0,
                composer = ComposerMode.SEND,
                actionTarget = null,
                selectedId = null,
                picked = emptyMap(),
                mentionDismissedAt = null,
                attachmentError = null
            )
            return
        }
        val replyTo = if (current.composer == ComposerMode.REPLY) postIdOf(current.actionTarget) else null
        val mentions = MlsMentionAutocomplete.extractMentionedAnchors(text, current.picked)
        clearTransientMlsNotices(target)
        session.send(target.account, target.group, text, replyTo, mentions)
        local.value = current.copy(
            draft = "",
            draftCursor = 0,
            composer = ComposerMode.SEND,
            actionTarget = null,
            selectedId = null,
            picked = emptyMap(),
            mentionDismissedAt = null,
            attachmentError = null,
            cardNotice = null
        )
    }

    private fun react(target: Ids?, token: String, messageId: String? = null) {
        val id = messageId ?: local.value.selectedId
        local.value = local.value.copy(selectedId = null)
        if (!ChatReaction.accepts(token)) return
        val post = postOf(id) ?: return
        if (target == null || post.postId.isEmpty() || post.state == MlsGroupPostState.Deleted || state.value.mls?.readOnly != null) return
        val remove = post.reactions.any { it.token == token && it.mine }
        viewModelScope.launch { session.reactPost(target.account, target.group, post.postId, token, remove) }
    }

    private fun saveToNotepad(target: Ids?, messageId: String? = null) {
        val id = messageId ?: local.value.selectedId
        local.value = local.value.copy(selectedId = null, attachmentError = null)
        if (target == null) return
        val item = rowOf(id)
        val post = postOf(id) ?: return
        if (post.postId.isEmpty() || post.state == MlsGroupPostState.Deleted || item?.line != null) return
        val rawGroupName = latestInfo.group?.name?.takeIf { it.isNotBlank() }
            ?: target.title?.takeIf { it.isNotBlank() }
        val cleanSourceLabel = NotepadSpec.sanitizeSourceLabel(rawGroupName)
        viewModelScope.launch {
            when (val res = session.savePostToNotepad(target.account, target.group, post.postId, cleanSourceLabel)) {
                is ClientResult.Ready -> if (ids.value == target) channel.send(ChatEvent.SavedToNotepad)
                is ClientResult.Failed -> if (ids.value == target) {
                    local.value = local.value.copy(
                        attachmentError = failureSentence(res.problem.code, res.problem.statusName, res.problem.check)
                    )
                }
                is ClientResult.Unavailable -> if (ids.value == target) {
                    local.value = local.value.copy(attachmentError = UiText.Resource(R.string.group_chat_error_unavailable))
                }
            }
        }
    }

    private fun postOf(rowId: String?) = rowId?.removePrefix(MlsGroupChatMapping.POSTED)?.toLongOrNull()?.let { slot ->
        latest.window.posts.firstOrNull { it.logSeq == slot }
    }

    private fun postIdOf(rowId: String?): String? = rowId?.removePrefix(MlsGroupChatMapping.POSTED)?.toLongOrNull()?.let { slot ->
        remoteWindowPostId(slot)
    }

    private var latest: MlsTimelineState = MlsTimelineState()
    private var latestInfo: MlsInfoState = MlsInfoState()
    private var latestAdmin: MlsAdminState = MlsAdminState()
    private var lastShownLogSeq: Long = 0L
    private val latestInfoAdmin get() = latestInfo.group?.let { MlsAdminRules.isAdmin(it.myRole) } == true

    /** Extracts the group log sequence from a posted or service timeline row (`l`, `g`, `c`, `s`), ignoring local/placeholder rows. */
    private fun shownLogSeq(rowId: String): Long? {
        val prefix = rowId.firstOrNull() ?: return null
        if (prefix != 'l' && prefix != 'g' && prefix != 'c' && prefix != 's') return null
        return MlsGroupChatMapping.slotOf(rowId)
    }

    /** Highest `log_seq` among rows that actually render in the timeline (excludes hidden device-only commits). */
    private fun newestVisibleLogSeq(window: MlsTimelineWindow): Long = MlsLines.collapse(window.posts).mapNotNull { line ->
        when (line) {
            is MlsLine.Row -> line.post.logSeq
            is MlsLine.Group -> line.logSeq
            is MlsLine.Change -> line.logSeq
            is MlsLine.Settings -> line.logSeq
        }
    }.maxOrNull() ?: 0L

    private fun advanceReadIfAtTail(target: Ids, timeline: MlsTimelineState, info: MlsInfoState) {
        if (!timeline.loaded || timeline.window.trimmedNewest || timeline.window.gapAfter != null || timeline.readOnly != null) return
        val group = info.group ?: return
        val targetSeq = maxOf(timeline.window.newest, group.lastLogSeq)
        if (targetSeq <= 0L) return
        if (group.unread <= 0L && group.readLogSeq >= targetSeq) return
        val newestVisible = newestVisibleLogSeq(timeline.window)
        val atTail = newestVisible == 0L || (lastShownLogSeq > 0L && lastShownLogSeq >= newestVisible)
        if (atTail) {
            session.markRead(target.account, target.group, targetSeq)
        }
    }
    private fun canResetAgent(anchor: String): Boolean =
        state.value.mls?.readOnly == null && (latestInfoAdmin || anchor in ownedAgentAnchors.value)

    private fun remoteWindowPostId(slot: Long): String? = latest.window.posts.firstOrNull {
        it.logSeq == slot
    }?.postId?.takeIf { it.isNotEmpty() }

    private fun confirmDelete(target: Ids?) {
        val id = local.value.deleteTarget
        local.value = local.value.copy(deleteTarget = null)
        val slot = id?.removePrefix(MlsGroupChatMapping.POSTED)?.toLongOrNull() ?: return
        val postId = remoteWindowPostId(slot) ?: return
        if (target != null) {
            transcribeJobs.remove(postId)?.cancel()
            local.value = local.value.copy(
                transcriptOverrides = local.value.transcriptOverrides - postId,
                collapsedTranscriptPostIds = local.value.collapsedTranscriptPostIds - postId
            )
            session.deleteFailureShown(target.account, target.group)
            session.deletePost(target.account, target.group, postId)
        }
    }

    private fun pick(anchor: String, fallbackDisplay: String?) {
        val target = ids.value ?: return
        val member = membersNow(target)?.firstOrNull { it.anchor == anchor }
        val current = local.value
        val tag = member?.display?.takeIf { it.isNotBlank() } ?: fallbackDisplay?.takeIf { it.isNotBlank() } ?: return
        val active = MlsMentionAutocomplete.activeQuery(current.draft, current.draftCursor) ?: return
        val (updated, nextCursor) = MlsMentionAutocomplete.replace(current.draft, active, tag)
        val bounded = updated.take(MAX_DRAFT)
        local.value = current.copy(
            draft = bounded,
            draftCursor = nextCursor.coerceIn(0, bounded.length),
            picked = current.picked + (anchor to tag),
            mentionDismissedAt = null
        )
    }

    private var loadedMembers: List<org.ramflux.data.MlsGroupMember> = emptyList()
    private var membersRequested = false
    private var latestMembersLoading = false

    private fun membersNow(target: Ids): List<org.ramflux.data.MlsGroupMember>? = loadedMembers.takeIf { ids.value == target }

    private val autoDownloadAttempted = HashSet<String>()
    private val cacheProbed = HashSet<String>()

    private fun hydrateCachedAttachments(target: Ids, timeline: MlsTimelineState) {
        val candidates = ArrayList<Triple<String, Pair<String, Int>, org.ramflux.data.MlsGroupAttachment>>()
        for (post in timeline.window.posts) {
            if (post.state == MlsGroupPostState.Deleted || post.postId.isEmpty() || post.attachments.isEmpty()) continue
            post.attachments.forEachIndexed { index, att ->
                val key = MlsGroupChatMapping.POSTED + post.logSeq + "/" + index
                if (key in local.value.downloads || !cacheProbed.add(key)) return@forEachIndexed
                candidates += Triple(key, post.postId to index, att)
            }
        }
        if (candidates.isEmpty()) {
            autoDownloadVoiceNotes(target, timeline)
            return
        }
        viewModelScope.launch {
            val found = withContext(Dispatchers.IO) {
                buildMap {
                    for ((key, postIndex, att) in candidates) {
                        val path = session.cachedAttachment(
                            account = target.account,
                            groupId = target.group,
                            postId = postIndex.first,
                            index = postIndex.second,
                            fileName = att.name,
                            mime = att.mime,
                            expectedSize = att.size.takeIf { it > 0L },
                            voiceNote = att.voiceNote
                        )
                        if (path != null) put(key, path)
                    }
                }
            }
            if (ids.value != target) return@launch
            if (found.isNotEmpty()) {
                val cur = local.value
                local.value = cur.copy(
                    downloads = found + cur.downloads,
                    failedDownloads = cur.failedDownloads - found.keys
                )
            }
            autoDownloadVoiceNotes(target, latest)
        }
    }

    private fun autoDownloadVoiceNotes(target: Ids, timeline: MlsTimelineState) {
        if (timeline.readOnly != null) return
        for (post in timeline.window.posts) {
            if (post.state == MlsGroupPostState.Deleted || post.postId.isEmpty() || post.attachments.isEmpty()) continue
            post.attachments.forEachIndexed { index, att ->
                if (!att.voiceNote || att.expired || att.size !in 0L..org.ramflux.data.VoiceCacheIntegrity.MAX_AUTO_PRECACHE_BYTES) {
                    return@forEachIndexed
                }
                val key = MlsGroupChatMapping.POSTED + post.logSeq + "/" + index
                val cur = local.value
                if (key in cur.downloads || key in cur.downloading || !autoDownloadAttempted.add(key)) return@forEachIndexed
                local.value = cur.copy(
                    downloading = cur.downloading + key,
                    failedDownloads = cur.failedDownloads - key
                )
                viewModelScope.launch {
                    val alreadyCached = withContext(Dispatchers.IO) {
                        session.cachedAttachment(
                            account = target.account,
                            groupId = target.group,
                            postId = post.postId,
                            index = index,
                            fileName = att.name,
                            mime = att.mime,
                            expectedSize = att.size.takeIf { it > 0L },
                            voiceNote = true
                        )
                    }
                    if (alreadyCached != null) {
                        if (ids.value == target) {
                            val now = local.value
                            local.value = now.copy(
                                downloading = now.downloading - key,
                                downloads = now.downloads + (key to alreadyCached),
                                failedDownloads = now.failedDownloads - key
                            )
                        }
                        return@launch
                    }
                    val res = try {
                        session.downloadAttachment(
                            account = target.account,
                            groupId = target.group,
                            postId = post.postId,
                            index = index,
                            fileName = att.name,
                            mime = att.mime,
                            expectedSize = att.size.takeIf { it > 0L },
                            voiceNote = true
                        )
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        if (ids.value == target) {
                            val now = local.value
                            local.value = now.copy(
                                downloading = now.downloading - key,
                                failedDownloads = now.failedDownloads + (key to "read_failed")
                            )
                        }
                        return@launch
                    }
                    if (ids.value != target) return@launch
                    when (res) {
                        is ClientResult.Ready -> {
                            val path = withContext(Dispatchers.IO) { res.value.takeIf { File(it).isFile } }
                            if (ids.value != target) return@launch
                            val now = local.value
                            local.value = now.copy(
                                downloading = now.downloading - key,
                                downloads = if (path != null) now.downloads + (key to path) else now.downloads,
                                failedDownloads = if (path != null) {
                                    now.failedDownloads - key
                                } else {
                                    now.failedDownloads + (key to "read_failed")
                                }
                            )
                        }
                        is ClientResult.Failed -> {
                            val code = org.ramflux.data.MediaRefusals.code(res.problem)
                                ?: res.problem.statusName
                                ?: res.problem.check
                                ?: "failed"
                            val now = local.value
                            local.value = now.copy(
                                downloading = now.downloading - key,
                                failedDownloads = now.failedDownloads + (key to code)
                            )
                        }
                        is ClientResult.Unavailable -> {
                            val now = local.value
                            local.value = now.copy(
                                downloading = now.downloading - key,
                                failedDownloads = now.failedDownloads + (key to "unavailable")
                            )
                        }
                    }
                }
            }
        }
    }

    private fun rearmOfflineVoiceAutoDownloads(target: Ids) {
        val retryableFailedKeys = local.value.failedDownloads.entries
            .filter { (k, code) -> k !in local.value.downloads && isOfflineVoiceErrorCode(code) }
            .map { it.key }
        if (retryableFailedKeys.isEmpty()) return
        autoDownloadAttempted.removeAll(retryableFailedKeys.toSet())
        autoDownloadVoiceNotes(target, latest)
    }

    private fun autoDownloadStickers(target: Ids, timeline: MlsTimelineState) {
        if (timeline.readOnly != null) return
        for (post in timeline.window.posts) {
            if (post.postId.isEmpty() || post.attachments.size != 1 || !post.text.isNullOrBlank()) continue
            val att = post.attachments[0]
            if (att.expired) continue
            if (!StickerGuard.isStickerAttachment(att.name, att.mime, att.width, att.height, att.size)) continue
            val key = MlsGroupChatMapping.POSTED + post.logSeq + "/0"
            val cur = local.value
            if (key in cur.downloads || key in cur.downloading || !autoDownloadAttempted.add(key)) continue
            local.value = cur.copy(downloading = cur.downloading + key)
            viewModelScope.launch {
                val res = session.downloadAttachment(
                    account = target.account,
                    groupId = target.group,
                    postId = post.postId,
                    index = 0,
                    fileName = att.name,
                    mime = att.mime,
                    expectedSize = att.size.takeIf { it > 0L }
                )
                if (ids.value != target) return@launch
                val path = (res as? ClientResult.Ready)?.value?.let { candidate ->
                    withContext(Dispatchers.IO) { candidate.takeIf { File(it).isFile } }
                }
                if (ids.value != target) return@launch
                val now = local.value
                local.value = now.copy(
                    downloading = now.downloading - key,
                    downloads = if (path != null) now.downloads + (key to path) else now.downloads
                )
            }
        }
    }

    private fun syncGroupCards(target: Ids, timeline: MlsTimelineState) {
        val activeRefs = timeline.window.posts
            .asSequence()
            .filter { it.kind == MlsGroupPostKind.CARD && it.state != MlsGroupPostState.Deleted }
            .mapNotNull { it.surfaceRef?.takeIf { ref -> ref.isNotBlank() } }
            .distinct()
            .toList()
            .takeLast(CARD_WINDOW)
        val activeSet = activeRefs.toHashSet()
        if (cardQueue.isNotEmpty()) {
            val kept = cardQueue.filter { it in activeSet }
            cardQueue.clear()
            cardQueue.addAll(kept)
        }
        for (ref in activeRefs) {
            if (cards.state(target.account, ref) == null && cardOpenAttempted.add(ref)) {
                cardQueue.addLast(ref)
            }
        }
        if (cardQueue.isEmpty() || cardSyncJob?.isActive == true) return
        cardSyncJob = viewModelScope.launch {
            while (cardQueue.isNotEmpty() && ids.value == target) {
                val ref = cardQueue.removeFirst()
                val stillActive = latest.window.posts.any {
                    it.kind == MlsGroupPostKind.CARD &&
                        it.state != MlsGroupPostState.Deleted &&
                        it.surfaceRef == ref
                }
                if (!stillActive) continue
                if (cards.state(target.account, ref) == null) {
                    cards.show(target.account, ref, cardLook.locale, cardLook.dark)
                    if (ids.value == target) cardSyncRevision.value = cardSyncRevision.value + 1
                }
            }
        }
    }

    private fun retryUnopenedCards(target: Ids) {
        cardOpenAttempted.removeAll { ref -> cards.state(target.account, ref) == null }
        syncGroupCards(target, latest)
    }

    private fun cardInteract(target: Ids?, action: ChatAction.CardInteract) {
        if (target == null) return
        local.value = local.value.copy(cardNotice = null)
        viewModelScope.launch {
            val sent = cards.event(target.account, action.ref, action.key, action.event, action.seen)
            if (ids.value != target) return@launch
            val reply = (sent as? ClientResult.Ready)?.value
            if (reply == null) {
                revertCard(action)
                val notice = if ((sent as? ClientResult.Failed)?.problem?.outcome == ClientOutcome.UNKNOWN) {
                    uiText(R.string.chat_card_result_unknown)
                } else {
                    cardNotAppliedNotice(action)
                }
                if (notice != null) local.value = local.value.copy(cardNotice = notice)
                return@launch
            }
            when (reply.result) {
                "pending_submit" -> {
                    val submitted = cards.submit(target.account, action.ref)
                    if (ids.value != target) return@launch
                    when {
                        submitted is ClientResult.Failed ->
                            local.value = local.value.copy(cardNotice = cardSubmitFailure(submitted.problem))
                        submitted is ClientResult.Ready && submitted.value.result == "refused" ->
                            local.value = local.value.copy(cardNotice = uiText(R.string.chat_card_input_not_applied))
                    }
                }
                "stale_dropped" -> {
                    revertCard(action)
                    if (reply.reason != CardReply.ACCOUNT_RETIRED) {
                        cardNotAppliedNotice(action)?.let { notice ->
                            local.value = local.value.copy(cardNotice = notice)
                        }
                    }
                }
                else -> Unit
            }
        }
    }

    private fun cardNotAppliedNotice(action: ChatAction.CardInteract): UiText? {
        if (action.event !is CardEvent.Input) return uiText(R.string.chat_card_tap_again)
        val now = System.nanoTime()
        val last = inputNoticeAt[action.ref]
        if (last != null && now - last < INPUT_NOTICE_INTERVAL_NANOS) return null
        inputNoticeAt[action.ref] = now
        return uiText(R.string.chat_card_input_not_applied)
    }

    private fun revertCard(action: ChatAction.CardInteract) {
        val prev = local.value.cardStale[action.ref]?.second ?: 0L
        local.value = local.value.copy(cardStale = local.value.cardStale + (action.ref to (action.key to prev + 1L)))
    }

    private fun cardAnswer(target: Ids?, action: ChatAction.CardAnswer) {
        if (target == null) return
        viewModelScope.launch {
            val url = action.url
            if (url != null && (cards.state(target.account, action.ref)?.hostRequest?.get("url") as? JsonPrimitive)?.content != url) {
                return@launch
            }
            val answered = cards.slot(target.account, action.ref, action.slotId, action.requestId, action.token, action.outcome)
            if (ids.value != target) return@launch
            val reply = (answered as? ClientResult.Ready)?.value
            if ((answered as? ClientResult.Failed)?.problem?.outcome == ClientOutcome.UNKNOWN) {
                local.value = local.value.copy(cardNotice = uiText(R.string.chat_card_result_unknown))
                return@launch
            }
            if (reply?.result == "approval_changed") {
                local.value = local.value.copy(cardNotice = uiText(R.string.chat_card_request_changed))
                return@launch
            }
            if (reply == null || reply.result == "stale_dropped") {
                val retired = reply?.reason == CardReply.ACCOUNT_RETIRED
                if (action.outcome != CardSlotOutcome.CANCEL && !retired) {
                    local.value = local.value.copy(cardNotice = uiText(R.string.chat_card_tap_again))
                }
                return@launch
            }
            if (url != null && reply.result == "opened") channel.send(ChatEvent.OpenUrl(url))
        }
    }

    private fun cardShow(target: Ids?, ref: String) {
        if (target == null) return
        local.value = local.value.copy(cardNotice = null)
        viewModelScope.launch {
            cards.show(target.account, ref, cardLook.locale, cardLook.dark)
            if (ids.value == target) cardSyncRevision.value = cardSyncRevision.value + 1
        }
    }

    private fun cardResync(target: Ids?, ref: String) {
        if (target == null) return
        local.value = local.value.copy(cardNotice = null)
        viewModelScope.launch {
            cards.dispose(target.account, ref)
            cards.show(target.account, ref, cardLook.locale, cardLook.dark)
            if (ids.value == target) cardSyncRevision.value = cardSyncRevision.value + 1
        }
    }

    private fun cardLookChanged(target: Ids?, locale: String, dark: Boolean) {
        if (cardLook.locale == locale && cardLook.dark == dark) return
        cardLook = CardLook(locale, dark)
        if (target == null) return
        viewModelScope.launch { cards.present(target.account, locale, dark) }
    }

    private fun clearTransientMlsNotices(target: Ids) {
        transientNoticeJob?.cancel()
        transientNoticeJob = null
        if (latest.mutationNotice != null) {
            session.mutationNoticeShown(target.account, target.group)
        }
        if (latest.deleteFailure != null) {
            session.deleteFailureShown(target.account, target.group)
        }
    }

    init {
        // Keep the latest session values for the lookups of an action (post ids and member names); the screen state is separate.
        viewModelScope.launch {
            remote.collect {
                latest = it.timeline
                latestInfo = it.info
                latestAdmin = it.admin
                loadedMembers = it.members.rows
                latestMembersLoading = it.members.loading
                ids.value?.let { target ->
                    val hasTransientNotice = it.timeline.mutationNotice != null || it.timeline.deleteFailure != null
                    if (!hasTransientNotice) {
                        transientNoticeJob?.cancel()
                        transientNoticeJob = null
                    } else if (transientNoticeJob?.isActive != true) {
                        transientNoticeJob = viewModelScope.launch {
                            delay(TRANSIENT_NOTICE_TTL_MS)
                            if (ids.value == target) {
                                clearTransientMlsNotices(target)
                            }
                        }
                    }
                    followShow(target)
                    advanceReadIfAtTail(target, it.timeline, it.info)
                    hydrateCachedAttachments(target, it.timeline)
                    autoDownloadStickers(target, it.timeline)
                    syncGroupCards(target, it.timeline)
                    if (it.timeline.loaded && !ownedAgentsLoaded && ownedAgentsJob?.isActive != true) {
                        ownedAgentsLoaded = true
                        ownedAgentsJob = viewModelScope.launch {
                            val loaded = agents.ownedActiveAnchors(target.account)
                            if (ids.value == target) {
                                ownedAgentAnchors.value = loaded
                            }
                        }
                    }
                }
            }
        }
    }

    private companion object {
        const val MLS_PREFIX = "mls:"
        const val STOP_MS = 5_000L
        const val MAX_DRAFT = 65_536
        const val MAX_BANNERS = 2
        const val SHOW_PAGES = 12
        const val CARD_WINDOW = 24
        const val INPUT_NOTICE_INTERVAL_NANOS = 5_000_000_000L
        const val TRANSIENT_NOTICE_TTL_MS = 5_000L
    }
}
