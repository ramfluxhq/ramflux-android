// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.chat
import androidx.annotation.VisibleForTesting
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import java.io.File
import java.util.UUID
import javax.inject.Inject
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toPersistentList
import kotlinx.collections.immutable.toPersistentMap
import kotlinx.collections.immutable.toPersistentSet
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonPrimitive
import org.ramflux.data.*
import org.ramflux.data.cards.CardEvent
import org.ramflux.data.cards.CardReply
import org.ramflux.data.cards.CardSessionRepository
import org.ramflux.data.cards.CardSlotOutcome
import org.ramflux.data.cards.CardState
import org.ramflux.data.cards.CardSurfaceRef
import org.ramflux.data.cards.UnavailableCardSessionRepository
import org.ramflux.designsystem.UiText
import org.ramflux.designsystem.failureSentence
import org.ramflux.designsystem.uiText
import org.ramflux.feature.chat.impl.R

@HiltViewModel
class ChatViewModel @Inject constructor(
    private val history: MessageHistoryRepository,
    private val accounts: AccountAccessRepository,
    private val session: ClientSessionRepository,
    private val drafts: ChatDraftRepository,
    private val media: MediaRepository,
    private val stager: MediaStager,
    private val queue: MediaTransfers,
    private val cards: CardSessionRepository,
    store: ChatOutboxRepository = MemoryChatOutbox(),
    private val identity: ContactIdentityRepository = UnavailableContactIdentity,
    private val avatars: AvatarRepository = NoOpAvatarRepository,
    private val agents: AgentDirectoryRepository = UnavailableAgentDirectory,
    private val network: NetworkConnectivity = NetworkConnectivity { false },
    private val tasks: TaskDirectoryRepository = UnavailableTaskDirectory,
    private val contacts: ContactDirectoryRepository = UnavailableContactDirectory,
    private val identities: IdentityDirectoryRepository = UnavailableIdentityDirectory
) : ViewModel() {
    /**
     * The outbox and the one gate of its sends. The application hands its process-wide gate; a host that hands a bare store
     * (tests, previews) gets a gate over it for this view model.
     */
    private val outboxStore: ChatOutboxCoordinator =
        store as? ChatOutboxCoordinator ?: ChatOutboxCoordinator(store, CoroutineScope(SupervisorJob() + Dispatchers.Main))

    /** For hosts without an application-wide transfer queue: downloads then end with this chat. */
    constructor(
        history: MessageHistoryRepository,
        accounts: AccountAccessRepository,
        session: ClientSessionRepository,
        drafts: ChatDraftRepository,
        media: MediaRepository,
        stager: MediaStager
    ) : this(history, accounts, session, drafts, media, stager, localQueue(media, session), UnavailableCardSessionRepository())

    /** For hosts that keep no drafts and no media (tests and previews). */
    constructor(
        history: MessageHistoryRepository,
        accounts: AccountAccessRepository,
        session: ClientSessionRepository,
        drafts: ChatDraftRepository = NoChatDrafts,
        identity: ContactIdentityRepository = UnavailableContactIdentity
    ) : this(
        history, accounts, session, drafts, UnavailableMediaRepository(), NoMediaStager, localQueue(UnavailableMediaRepository(), session),
        UnavailableCardSessionRepository(), MemoryChatOutbox(), identity
    )

    private data class Target(val account: String, val conversation: String, val group: String?)
    private var target: Target? = null

    /** The loaded window in reading order (oldest first), mapped once per page, bounded by [WINDOW]. */
    private val window = ArrayList<TimelineItem>()

    /** Millisecond HLC timestamps of confirmed rows in [window], keyed by row id, when supplied by Core. */
    private val windowHlcMs = HashMap<String, Long>()
    private var older: String? = null

    /** Rows were trimmed from the newest end; live pages are not merged until the window is reset. */
    private var detached = false
    private var olderJob: Job? = null
    private val outbox = LinkedHashMap<String, Outgoing>()
    private val onlineRetryJobs = HashMap<String, Job>()
    private val statusPollJobs = HashMap<String, Job>()

    /** Confirmed own server row ids already consumed by reconciled outbox entries in the current conversation. */
    private val consumedOwnRowIds = HashSet<String>()

    /** Injectable wall clock for deterministic expiry and progress tests. */
    @VisibleForTesting var clockMs: () -> Long = System::currentTimeMillis

    /** Terminal `conversation.send.changed` events seen for operations in this chat (guards event-before-response races). */
    private val settledSendEvents = LinkedHashMap<String, SendChangedSignal>()

    /** Media sends admitted moments ago by local id, so a delete confirmed just after still finds the message. */
    private val recentlySent = LinkedHashMap<String, Outgoing>()

    /** The target whose sealed outbox was read back; until then nothing is written over it. */
    private var outboxRestored: Target? = null

    /** The outbox as the store last confirmed it, and the snapshot being written now; set only from a write's result. */
    private var persistedOutbox: List<QueuedSend>? = null
    private var writingOutbox: List<QueuedSend>? = null
    private val outboxWrites = Mutex()

    /** The SDK reported sending available for the open conversation (queued sends may go). */
    private var sendReady = false
    private var lastShownId: String? = null
    private var lastMarked: String? = null
    private var lastConfirmedMarked: String? = null
    private var trailingPeerReadId: String? = null
    private var lastMarkedTrailingId: String? = null
    private var allVisibleIncomingRead = false
    private var markRefused = false
    private var unreadAtOpen = 0L
    private var dividerPlaced = false
    private var draftJob: Job? = null

    /**
     * The target whose sealed draft is known: restored from the store, or typed since the state was reset. Until then the
     * composer is empty only because the draft has not been read yet, and sealing it would erase the stored draft (a blank
     * save deletes it): a session transition while the restore is in flight lost the draft across background and lock.
     */
    private var draftKnown: Target? = null

    /** Attachment references of the window by key, the files this device holds, and transfers in flight. */
    private val references = HashMap<String, MediaAttachment>()
    private val referenceOwn = HashMap<String, Boolean>()
    private val autoVoicePrecacheAttempted = HashSet<String>()
    private var peerUntrusted = false
    private val located = HashMap<String, String>()
    private val transfers = HashMap<String, TransferState>()
    private var transferWatch: Job? = null
    private var pendingViewerKey: String? = null

    /** In-flight or RPC-settled voice transcript UI states keyed by `messageId`, plus session-only collapsed ids. */
    private val voiceTranscriptStates = HashMap<String, VoiceTranscriptUiState>()
    private val collapsedTranscriptIds = HashSet<String>()
    private val transcribeJobs = HashMap<String, Job>()

    /** `attachment.limits` of the open account: the device cap named in the refusal text. */
    private var mediaLimits = MediaLimits.DEFAULT

    /** Attachments the gallery loaded beyond the timeline window, by key, in gallery order. */
    private val galleryRefs = LinkedHashMap<String, MediaAttachment>()
    private val galleryMedia = ArrayList<String>()
    private val galleryFiles = ArrayList<String>()
    private var galleryCursor: String? = null
    private var galleryJob: Job? = null

    /** Agent surfaces of the conversation by reference, in page order; each card's state is held by the card runtime. */
    private val cardRefs = LinkedHashMap<String, CardSurfaceRef>()
    private val surfaceReactions = HashMap<String, List<MessageReaction>>()
    private val surfaceOwn = HashMap<String, Boolean>()
    private val tombstonedSurfaceIds = HashSet<String>()
    private var cardJob: Job? = null

    /** The last control per card whose event the runtime dropped as stale; the renderer reverts that field. */
    private val cardStale = HashMap<String, Pair<String, Long>>()

    /** When each card last said an input was not applied (monotonic nanoseconds); the notice is shown at most once per interval. */
    private val inputNoticeAt = HashMap<String, Long>()

    /** The locale and theme the cards draw with, as the screen reports them. */
    private var cardLook = CardLook("en", false)
    private var needsResumeRefresh = false

    /** Direct-chat tasks and linked approvals (`task.list`, `grant.list`, `agent.approval.list`). */
    private val taskRecords = LinkedHashMap<String, TaskRecord>()
    private val taskPermissions = LinkedHashMap<String, TaskPermission>()
    private val settledTaskApprovals = HashSet<String>()
    private val agentRunApprovals = LinkedHashMap<String, AgentRunApproval>()
    private val settledAgentApprovals = HashSet<String>()
    private var lastAgentApprovalDecidedAtMs = 0L
    private val taskExpanded = HashSet<String>()
    private val taskBusy = HashSet<String>()
    private val taskDeclining = HashSet<String>()
    private val taskNotices = HashMap<String, UiText>()
    private val taskMutationJobs = HashMap<String, Job>()
    private var taskJob: Job? = null
    private var taskReloadPending = false
    private var taskWatch: Job? = null
    private var taskWatchTarget: Target? = null

    init {
        // A card that changed (signed update, lifecycle, sync) redraws the timeline.
        viewModelScope.launch { cards.revision.drop(1).collect { if (target != null) publish() } }
        // Network handover / return online immediately retries queued sends and re-arms offline voice pre-cache.
        viewModelScope.launch {
            network.networkChanges.collect {
                val current = target
                if (current != null && outboxRestored == current && workable()) resendQueued()
                if (current != null && workable() && network.isOnline()) rearmVoiceAutoPrecache(current)
            }
        }
        // Engaging the app lock immediately clears all in-memory DM task/approval state and stops task updates.
        viewModelScope.launch {
            session.status.map { it.appLock == AppLockPhase.LOCKED }.distinctUntilChanged().drop(1).collect { locked ->
                if (locked) {
                    clearTasks(republish = true)
                } else {
                    val currentTarget = target
                    if (currentTarget != null && currentTarget.group == null && session.status.value.phase == ClientPhase.OPEN) {
                        ensureTaskWatch(currentTarget)
                        loadTasks(currentTarget)
                    }
                }
            }
        }
    }

    /** Staged items of the open send preview, in the order they will be sent. */
    private val previewItems = ArrayList<StagedMedia>()
    private var previewJob: Job? = null

    /** What the open forward chooser re-sends: one message, or one item of it. */
    private data class Forwarding(val target: Target, val messageId: String, val index: Int?, val cursor: String?)
    private var forwarding: Forwarding? = null
    private var forwardJob: Job? = null
    private val local = MutableStateFlow(ChatState())
    private val channel = Channel<ChatEvent>(Channel.BUFFERED)
    val events = channel.receiveAsFlow()

    /** The identity change sheet; its accept runs only from [ChatAction.AcceptIdentity]. */
    private val review =
        IdentityReview(identity, viewModelScope) { account, contact, outcome, anchor ->
            reviewOutcome(account, contact, outcome, anchor)
        }

    /** The direct peer's contact identifier of the open conversation, as the header reported it. */
    private var peerRoot: String? = null

    /** A blocked direct send tapped before the header named the peer: it is retried once the header read has run. */
    private var pendingRetry: String? = null

    /** The change the peer's last `contact.identity_changed` event (or status read) delivered and the person has not accepted. */
    private var pendingChange: IdentityChange? = null

    /** Local service lines (identity changed, accepted, fork recovered), in arrival order; never message rows. */
    private data class LocalServiceLine(val item: MessageItem, val atMs: Long, val anchorId: String?)
    private val serviceLines = ArrayList<LocalServiceLine>()
    private val lineKeys = HashSet<Any>()
    val state = combine(local, session.status, review.state) { screen, status, sheet ->
        if (status.phase == ClientPhase.OPEN) {
            screen.copy(
                peerTyping = screen.peerTyping && screen.agentApprovals.isEmpty(),
                review = sheet
            )
        } else {
            ChatState(problem = uiText(R.string.ui_private_data_is_closed))
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000, replayExpirationMillis = 0), ChatState())
    private var request: Job? = null
    private var enrichmentJob: Job? = null
    private var avatarJob: Job? = null
    private var loadedAvatarKey: Pair<String, String>? = null
    private var watch: Job? = null
    private var watchTarget: Target? = null
    private var typingJob: Job? = null
    private var typingCooldown: Job? = null
    private var typingExpiry: Job? = null
    private var typingActive = false
    private var typingRefused = false
    private var activeAgentTurnId: String? = null

    /** The PRX history erase steps of the open conversation, by PRX target (null: PRX named none). */
    private val eraseSteps = LinkedHashMap<String?, HistoryEraseState>()

    /** Short optimistic DM reaction holds keyed by `(messageId, token)` across immediate pre-commit `read()`. */
    private data class PendingDmReaction(
        val messageId: String,
        val token: String,
        val remove: Boolean,
        val baselineCount: Int,
        val baselineMine: Boolean,
        val expiresAtMs: Long
    )
    private val pendingDmReactions = LinkedHashMap<Pair<String, String>, PendingDmReaction>()

    /** The last message this chat deleted for everyone, which a PRX history erase retry deletes again. */
    private var lastErased: Pair<Target, String>? = null
    private var needsRefresh = false
    private var needsHeaderRefresh = false
    private var ticket = 0L

    /**
     * The peer's header title as last read for [Target]. A session phase change resets [local], and the re-read
     * after it keeps this title until the header names the conversation again, so the generic title never flashes.
     */
    private var namedHeader: Pair<Target, UiText>? = null
    private val lifecycle = viewModelScope.launch {
        session.status.map { it.phase to it.generation }.distinctUntilChanged().collect { (phase, _) ->
            // Lock or session loss: seal the draft before the in-memory state is dropped.
            sealDraft()
            review.close()
            stager.dropMemory()
            request?.cancel()
            enrichmentJob?.cancel()
            avatarJob?.cancel()
            loadedAvatarKey = null
            watch?.cancel()
            watchTarget = null
            identityWatch?.cancel()
            identityTarget = null
            clearPeerTypingClock()
            stopTyping()
            typingRefused = false
            ticket++
            resetTimeline()
            local.value = ChatState()
            val openTarget = target
            if (phase == ClientPhase.OPEN && openTarget != null) {
                local.value = ChatState(
                    conversationId = openTarget.conversation,
                    title = namedHeader?.takeIf { it.first == openTarget }?.second,
                    isNotepad = NotepadSpec.isNotepadId(openTarget.conversation)
                )
                ensureWatch(openTarget)
                ensureTaskWatch(openTarget)
                restoreDraft(openTarget)
                restoreOutbox(openTarget)
                onAction(ChatAction.Refresh)
            }
        }
    }

    /**
     * Return to the foreground or app unlock (same session, same generation): queued sends go again, now that the
     * account can act again. Deletes for everyone continue in the application queue, whichever chat is open.
     */
    private val resumer = viewModelScope.launch {
        var wasWorkable = workable()
        var wasPausedWhileOpen = false
        session.status.collect { status ->
            val live = status.isLive()
            if (!live) {
                needsResumeRefresh = true
                if (status.phase == ClientPhase.OPEN) {
                    wasPausedWhileOpen = true
                } else {
                    wasPausedWhileOpen = false
                }
            } else if (wasPausedWhileOpen) {
                wasPausedWhileOpen = false
                val currentTarget = target
                if (currentTarget != null) {
                    ensureWatch(currentTarget)
                    ensureTaskWatch(currentTarget)
                    if (request?.isActive != true && (!local.value.loaded || local.value.problem != null || needsResumeRefresh)) {
                        needsResumeRefresh = false
                        read()
                    }
                    lastShownId?.let(::shown)
                }
            }
            val now = workable()
            if (now && !wasWorkable && target != null && outboxRestored == target) resendQueued()
            wasWorkable = now
        }
    }

    /**
     * A chat whose account was closed when it opened restores its outbox when the account opens. While the account is
     * closed (app lock, a lock not read yet) the decoded outbox and the sends admitted moments ago leave memory; they are
     * read back from the sealed store at the next opening.
     */
    private val openWatch = viewModelScope.launch {
        queue.open.collect { accounts ->
            val current = target ?: return@collect
            if (current.account !in accounts) {
                if (outboxRestored == current || outbox.isNotEmpty() || recentlySent.isNotEmpty()) dropOutbox()
                return@collect
            }
            if (outboxRestored != current && session.status.value.phase == ClientPhase.OPEN) {
                restoreOutbox(current)
            }
        }
    }

    /** The decoded outbox leaves memory (its account closed); nothing is written over the store until it is read back. */
    private fun dropOutbox() {
        cancelAllOnlineRetries()
        local.update { it.copy(cancelSend = null, removeSend = null, confirmDelete = null) }
        outbox.clear()
        settledSendEvents.clear()
        recentlySent.clear()
        pendingDmReactions.clear()
        outboxRestored = null
        persistedOutbox = null
        writingOutbox = null
        publish()
    }

    /** Deletes for everyone of the open conversation change their rows. */
    private val deleteWatch = viewModelScope.launch {
        queue.deleting.drop(1).collect { if (target != null && outboxRestored == target) publish() }
    }

    /**
     * The open account can send: the session is open, not suspended in the background, and the app lock reads open. An
     * app lock not read yet is not open.
     */
    private fun workable(): Boolean {
        val status = session.status.value
        return status.phase == ClientPhase.OPEN && !status.suspended && status.appLock == AppLockPhase.OPEN
    }

    fun onAction(action: ChatAction) {
        if (target?.group != null && groupUnavailable(action)) {
            // Media, edit, reply, reactions, forward and delete in MLS groups arrive with batch GROUP-MLS-UI.
            local.update { it.copy(selectedId = null, problem = uiText(R.string.chat_group_not_in_build)) }
            return
        }
        when (action) {
            is ChatAction.Load -> {
                val next = Target(action.accountId, action.conversationId, action.groupId)
                if (target != next) {
                    sealDraft()
                    review.close()
                    request?.cancel()
                    enrichmentJob?.cancel()
                    avatarJob?.cancel()
                    loadedAvatarKey = null
                    watch?.cancel()
                    watchTarget = null
                    identityWatch?.cancel()
                    identityTarget = null
                    clearPeerTypingClock()
                    stopTyping()
                    typingRefused = false
                    eraseSteps.clear()
                    ticket++
                    resetTimeline()
                    target = next
                    val isNotepad = NotepadSpec.isNotepadId(next.conversation)
                    val cachedHeader = if (next.group == null) history.cachedHeader(next.account, next.conversation) else null
                    val resolvedNotepad = isNotepad || cachedHeader?.isNotepad == true
                    val cachedTitle = if (resolvedNotepad) {
                        UiText.Data(NotepadSpec.DEFAULT_TITLE)
                    } else {
                        (cachedHeader?.title?.takeIf { it.isNotBlank() } ?: action.title?.takeIf { it.isNotBlank() })
                            ?.let { UiText.Data(it) }
                    }
                    val cachedAvatar = if (resolvedNotepad || next.group != null) {
                        null
                    } else {
                        cachedHeader?.peer?.let { avatars.cachedContactPath(next.account, it) }
                            ?: cachedHeader?.peerPrincipalId?.let { avatars.cachedContactPath(next.account, it) }
                    }
                    val cachedPeerName = if (resolvedNotepad) {
                        null
                    } else {
                        cachedHeader?.title?.takeIf { it.isNotBlank() } ?: action.title?.takeIf { it.isNotBlank() }
                    }
                    val cachedPage = if (next.group == null) history.cachedPage(next.account, next.conversation) else null
                    local.value = ChatState(
                        conversationId = next.conversation,
                        title = cachedTitle,
                        peerName = cachedPeerName,
                        titleAi = !resolvedNotepad && cachedHeader?.ai == true,
                        agentVoiceCallCapable = !resolvedNotepad && cachedHeader?.ai == true && cachedHeader.voiceCallCapable,
                        peerAvatarPath = cachedAvatar,
                        isNotepad = resolvedNotepad,
                        loaded = cachedPage != null
                    )
                    if (cachedPage != null) {
                        unreadAtOpen = if (resolvedNotepad) 0L else (cachedHeader?.unread ?: 0L)
                        merge(cachedPage, ticket)
                        publish()
                        dividerPlaced = false
                    }
                    ensureWatch(next)
                    ensureTaskWatch(next)
                    restoreDraft(next)
                    restoreOutbox(next)
                    read()
                }
            }
            ChatAction.Refresh -> if (request?.isActive != true) {
                needsResumeRefresh = false
                read(forceHeaderRefresh = true)
            }
            ChatAction.Resume -> {
                if (!session.status.value.isLive()) {
                    needsResumeRefresh = true
                } else {
                    val currentTarget = target
                    if (currentTarget != null) {
                        ensureWatch(currentTarget)
                        ensureTaskWatch(currentTarget)
                    }
                    if (
                        request?.isActive != true &&
                        (!local.value.loaded || local.value.problem != null || watch?.isActive != true || needsResumeRefresh)
                    ) {
                        val forceHeader = needsResumeRefresh
                        needsResumeRefresh = false
                        read(forceHeaderRefresh = forceHeader)
                    }
                    if (currentTarget != null) {
                        reconcileInFlightSends(currentTarget)
                        reconcileReadWatermark(currentTarget)
                    }
                }
            }
            is ChatAction.Draft -> if (!local.value.sending && target != null && session.status.value.phase == ClientPhase.OPEN) {
                val text = action.text.take(65536)
                local.update { it.copy(draft = text) }
                if (local.value.composer != ComposerMode.EDIT) draftKnown = target
                if (local.value.composer == ComposerMode.SEND) syncTyping(text.isNotBlank())
                if (local.value.composer != ComposerMode.EDIT) scheduleDraftSave()
            }
            ChatAction.Send -> if (local.value.draft.isNotBlank()) {
                if (local.value.composer == ComposerMode.SEND) {
                    enqueue()
                } else if (!local.value.sending) {
                    // A timeline refresh still running (events arrive often) must not swallow a reply or an edit: it
                    // is cancelled and read again after the change.
                    if (request?.isActive == true) needsRefresh = true
                    request?.cancel()
                    compose(local.value.composer)
                }
            }
            is ChatAction.SendSticker -> sendSticker(action.packId, action.stickerId)
            is ChatAction.SendVoiceNote -> sendVoiceNote(action)
            is ChatAction.FetchVoiceNote -> fetchVoiceNote(action.key)
            is ChatAction.MarkVoicePlayed -> markVoicePlayed(action.messageId)
            is ChatAction.TranscribeVoiceNote -> transcribeVoiceNote(action.messageId, action.force)
            is ChatAction.ToggleVoiceTranscript -> toggleVoiceTranscript(action.messageId)
            is ChatAction.CopyVoiceTranscript -> copyVoiceTranscript(action.messageId)
            ChatAction.Back -> {
                sealDraft()
                request?.cancel()
                watch?.cancel()
                watchTarget = null
                identityWatch?.cancel()
                identityTarget = null
                review.close()
                clearPeerTypingClock()
                stopTyping()
                ticket++
                resetTimeline()
                local.value = ChatState()
                target = null
                viewModelScope.launch { channel.send(ChatEvent.Back) }
            }
            is ChatAction.Select -> if (target != null && session.status.value.phase == ClientPhase.OPEN) {
                local.update { it.copy(selectedId = action.id) }
            }
            ChatAction.Dismiss -> local.update { it.copy(selectedId = null) }
            ChatAction.Reply -> {
                val actionable = resolveActionableTarget()
                if (actionable != null) {
                    local.update {
                        it.copy(
                            composer = ComposerMode.REPLY,
                            actionTarget = actionable.wireMessageId,
                            expectedRevision = 0,
                            selectedId = null
                        )
                    }
                } else {
                    local.update { it.copy(selectedId = null) }
                }
            }
            ChatAction.Edit -> selected()?.let { row ->
                val text = (row.content as? UiText.Data)?.value
                if (row.delivery == null && isConfirmedWireId(row.id) && row.own && !row.deleted &&
                    !row.placeholder && !row.service && text != null
                ) {
                    local.update {
                        it.copy(
                            composer = ComposerMode.EDIT,
                            actionTarget = row.id,
                            expectedRevision = row.revision,
                            draft = text,
                            selectedId = null
                        )
                    }
                } else {
                    local.update { it.copy(selectedId = null) }
                }
            }
            is ChatAction.React -> {
                val actionable = resolveActionableTarget(action.messageId ?: local.value.selectedId)
                if (actionable != null && ChatReaction.accepts(action.token)) {
                    val existing = actionable.reactions.firstOrNull { it.token == action.token }
                    val remove = existing?.mine == true
                    val baselineCount = existing?.count ?: 0
                    val baselineMine = existing?.mine == true
                    val targetId = actionable.wireMessageId
                    val token = action.token
                    mutate(targetId) { account, conversation, id, operation ->
                        history.react(account, conversation, id, token, remove, operation).also { res ->
                            if (res is ClientResult.Ready) {
                                pendingDmReactions[id to token] = PendingDmReaction(
                                    messageId = id,
                                    token = token,
                                    remove = remove,
                                    baselineCount = baselineCount,
                                    baselineMine = baselineMine,
                                    expiresAtMs = clockMs() + 15_000L
                                )
                            }
                        }
                    }
                } else {
                    local.update { it.copy(selectedId = null) }
                }
            }
            ChatAction.Copy -> selected()?.let { row ->
                val text = (row.content as? UiText.Data)?.value
                local.update { it.copy(selectedId = null) }
                if (text != null && !row.deleted && !row.placeholder) viewModelScope.launch { channel.send(ChatEvent.Copy(text)) }
            }
            ChatAction.DeleteForMe -> askDelete(MessageDeleteScope.LOCAL)
            ChatAction.DeleteForEveryone -> askDelete(MessageDeleteScope.EVERYONE)
            ChatAction.RetryErase -> retryErase()
            ChatAction.DismissDelete -> local.update { it.copy(confirmDelete = null) }
            ChatAction.ConfirmDelete -> local.value.confirmDelete?.let { ask ->
                local.update { it.copy(confirmDelete = null) }
                when (ask.scope) {
                    MessageDeleteScope.LOCAL -> deleteForMe(ask.id)
                    MessageDeleteScope.EVERYONE -> deleteForEveryone(ask.id)
                }
            }
            ChatAction.CancelComposer -> {
                val editing = local.value.composer == ComposerMode.EDIT
                local.update {
                    it.copy(
                        composer = ComposerMode.SEND,
                        actionTarget = null,
                        expectedRevision = 0,
                        draft = if (editing) "" else it.draft
                    )
                }
                if (editing) target?.let { restoreDraft(it) }
            }
            ChatAction.LoadOlder -> loadOlder()
            is ChatAction.Shown -> shown(action.id)
            is ChatAction.Retry -> retry(action.id)
            is ChatAction.Discard -> outbox[action.id]?.takeIf { !it.issued }?.let { outgoing ->
                // Only a send whose request never left this device is dropped here; any other ends through a delete for
                // everyone. A media send is dropped by the local cancel sequence; a discarded send leaves no staged file.
                cancelOnlineRetry(action.id)
                if (outgoing.staged.isEmpty() && outgoing.media.isEmpty()) {
                    outbox.remove(action.id)
                    publish()
                } else {
                    discardLocally(action.id, outgoing)
                }
            }
            is ChatAction.DeleteSend -> if (outbox[action.id]?.issued == true) local.update { it.copy(cancelSend = action.id) }
            is ChatAction.RemoveFromPhone -> if (outbox[action.id]?.stopped == true ||
                deleteJob(action.id)?.outcome.let { it == DeleteOutcome.UNDECIDED || it == DeleteOutcome.NOT_DELETED }
            ) {
                local.update { it.copy(removeSend = action.id) }
            }
            ChatAction.ConfirmRemove -> confirmRemove()
            ChatAction.DismissRemove -> local.update { it.copy(removeSend = null) }
            ChatAction.Details -> if (target != null) viewModelScope.launch { channel.send(ChatEvent.Details) }
            ChatAction.Call -> if (
                target != null &&
                !local.value.isNotepad &&
                !NotepadSpec.isNotepadId(target?.conversation) &&
                local.value.groupId == null &&
                (!local.value.titleAi || local.value.agentVoiceCallCapable)
            ) {
                viewModelScope.launch { channel.send(ChatEvent.Call) }
            }
            ChatAction.VideoCall -> if (
                target != null &&
                !local.value.isNotepad &&
                !NotepadSpec.isNotepadId(target?.conversation) &&
                local.value.groupId == null &&
                !local.value.titleAi
            ) {
                viewModelScope.launch { channel.send(ChatEvent.VideoCall) }
            }
            is ChatAction.CardInteract -> cardInteract(action)
            is ChatAction.CardAnswer -> cardAnswer(action)
            is ChatAction.CardShow -> cardShow(action.ref)
            is ChatAction.CardResync -> cardResync(action.ref)
            is ChatAction.CardAppearance -> cardLookChanged(action.locale, action.dark)
            ChatAction.Pause -> sealDraft()
            ChatAction.ReviewIdentity -> openReview()
            ChatAction.AcceptIdentity -> review.accept()
            ChatAction.LaterIdentity -> review.later()
            is ChatAction.OpenAttachment -> openAttachment(action.key)
            ChatAction.CloseViewer -> {
                pendingViewerKey = null
                local.update { it.copy(viewer = null, viewerPosition = null, viewerStream = null) }
            }
            is ChatAction.PauseTransfer -> pauseTransfer(action.key)
            is ChatAction.ResumeTransfer -> resumeTransfer(action.key)
            is ChatAction.CancelTransfer -> cancelTransfer(action.key)
            ChatAction.ConfirmCancelSend -> confirmCancelSend()
            ChatAction.DismissCancelSend -> local.update { it.copy(cancelSend = null) }
            is ChatAction.SaveAttachment -> handOver(action.key, FileUse.SAVE)
            is ChatAction.ShareAttachment -> handOver(action.key, FileUse.SHARE)
            is ChatAction.OpenElsewhere -> handOver(action.key, FileUse.OPEN)
            is ChatAction.Pick -> if (target != null && local.value.canSend) {
                viewModelScope.launch { channel.send(ChatEvent.Pick(action.source)) }
            }
            is ChatAction.Picked -> preview(action.uris, action.source)
            is ChatAction.PreviewRemove -> previewRemove(action.index)
            is ChatAction.PreviewMove -> previewMove(action.index)
            is ChatAction.PreviewCaption -> local.update { it.copy(preview = it.preview?.copy(caption = action.text.take(65536))) }
            ChatAction.PreviewSend -> previewSend()
            ChatAction.PreviewCancel -> previewCancel()
            is ChatAction.ViewerStep -> viewerStep(action.delta)
            is ChatAction.Forward -> openForward(action.messageId ?: local.value.selectedId, action.index)
            ChatAction.ForwardMore -> loadForwardTargets(more = true)
            is ChatAction.ForwardTo -> forwardTo(action.conversation)
            ChatAction.CloseForward -> closeForward()
            ChatAction.OpenGallery -> openGallery()
            ChatAction.GalleryMore -> loadGallery()
            is ChatAction.GalleryTab -> local.update { it.copy(gallery = it.gallery?.copy(tab = action.tab)) }.also { publishGallery() }
            ChatAction.CloseGallery -> closeGallery()
            ChatAction.Storage -> if (target != null) viewModelScope.launch { channel.send(ChatEvent.Storage) }
            // The MLS group chat's actions: a direct chat has no confirmation or mention picker of this kind.
            ChatAction.JumpToNewest, ChatAction.CancelDelete, ChatAction.MentionMore,
            ChatAction.MentionClose, ChatAction.MlsSkip, ChatAction.MlsConfirmSkip, ChatAction.MlsCancelSkip,
            ChatAction.MlsShowUndecryptable, ChatAction.MlsConfirmUndo, ChatAction.MlsCancelUndo, ChatAction.MlsOpenInvite,
            ChatAction.MlsOpenAlerts, ChatAction.MlsConfirmResetAgent, ChatAction.MlsCancelResetAgent,
            is ChatAction.MlsHideBanner, is ChatAction.MlsUndo, is ChatAction.MlsResetAgent,
            is ChatAction.MentionPick -> Unit
            is ChatAction.JoinGroupFromLink -> viewModelScope.launch { channel.send(ChatEvent.JoinGroupLink(action.link)) }
            is ChatAction.StopAgentTurn -> stopAgentTurn(action.agentAnchor, action.turnId)
            is ChatAction.TaskAccept -> mutateTask(action.taskId, TaskDecision.ACCEPT)
            is ChatAction.TaskDecline -> mutateTask(action.taskId, TaskDecision.DECLINE)
            is ChatAction.TaskRequestCancel -> requestTaskCancel(action.taskId)
            is ChatAction.TaskToggleSteps -> toggleTaskSteps(action.taskId)
            is ChatAction.TaskRequestApprovalDecision ->
                requestTaskApprovalDecision(action.taskId, action.reference, action.approve)
            ChatAction.TaskConfirmAction -> confirmTaskAction()
            ChatAction.TaskDismissConfirm -> local.update { it.copy(pendingTaskConfirm = null) }
            is ChatAction.SaveToNotepad -> saveToNotepad(action.messageId)
            ChatAction.AskClearNotepad -> if (local.value.isNotepad || NotepadSpec.isNotepadId(target?.conversation)) {
                local.update { it.copy(confirmClearNotepad = true) }
            }
            ChatAction.DismissClearNotepad -> if (!local.value.clearingNotepad) {
                local.update { it.copy(confirmClearNotepad = false) }
            }
            ChatAction.ConfirmClearNotepad -> confirmClearNotepad()
            is ChatAction.AgentApprovalDecide -> decideAgentRunApproval(action.approvalId, action.approve)
        }
    }

    private fun saveToNotepad(messageId: String?) {
        val currentTarget = target ?: return
        if (local.value.isNotepad || NotepadSpec.isNotepadId(currentTarget.conversation)) {
            local.update { it.copy(selectedId = null) }
            return
        }
        val actionable = resolveActionableTarget(messageId ?: local.value.selectedId) ?: run {
            local.update { it.copy(selectedId = null) }
            return
        }
        if (session.status.value.phase != ClientPhase.OPEN) {
            local.update { it.copy(selectedId = null) }
            return
        }
        val rawSourceName = local.value.peerName?.takeIf { it.isNotBlank() }
            ?: (local.value.title as? UiText.Data)?.value?.takeIf { it.isNotBlank() }
        val cleanSourceLabel = NotepadSpec.sanitizeSourceLabel(rawSourceName)
        val operationId = UUID.randomUUID().toString()
        local.update { it.copy(selectedId = null, problem = null) }
        viewModelScope.launch {
            val res = history.saveToNotepad(
                account = currentTarget.account,
                sourceConversationId = currentTarget.conversation,
                sourceMessageId = actionable.wireMessageId,
                sourceLabel = cleanSourceLabel,
                operationId = operationId
            )
            if (target != currentTarget) return@launch
            when (res) {
                is ClientResult.Ready -> channel.send(ChatEvent.SavedToNotepad)
                is ClientResult.Failed -> local.update { it.copy(problem = actionFailure(res.problem)) }
                is ClientResult.Unavailable -> local.update { it.copy(unavailable = res.reason.description()) }
            }
        }
    }

    private fun confirmClearNotepad() {
        val currentTarget = target ?: return
        if ((!local.value.isNotepad && !NotepadSpec.isNotepadId(currentTarget.conversation)) || local.value.clearingNotepad) {
            return
        }
        if (session.status.value.phase != ClientPhase.OPEN) return
        local.update { it.copy(clearingNotepad = true, problem = null) }
        viewModelScope.launch {
            when (val res = history.clearNotepad(currentTarget.account, currentTarget.conversation)) {
                is ClientResult.Ready -> {
                    runCatching { media.purgeConversation(currentTarget.account, currentTarget.conversation) }
                    runCatching { drafts.clear(currentTarget.account, currentTarget.conversation) }
                    if (target != currentTarget) return@launch
                    cancelAllOnlineRetries()
                    outbox.clear()
                    recentlySent.clear()
                    settledSendEvents.clear()
                    pendingDmReactions.clear()
                    references.clear()
                    referenceOwn.clear()
                    autoVoicePrecacheAttempted.clear()
                    located.clear()
                    transfers.clear()
                    transcribeJobs.values.forEach { it.cancel() }
                    transcribeJobs.clear()
                    voiceTranscriptStates.clear()
                    collapsedTranscriptIds.clear()
                    window.clear()
                    windowHlcMs.clear()
                    consumedOwnRowIds.clear()
                    older = null
                    detached = false
                    local.update {
                        it.copy(
                            confirmClearNotepad = false,
                            clearingNotepad = false,
                            selectedId = null,
                            composer = ComposerMode.SEND,
                            actionTarget = null,
                            expectedRevision = 0
                        )
                    }
                    publish()
                    if (request?.isActive == true) needsRefresh = true else read()
                }
                is ClientResult.Failed -> if (target == currentTarget) {
                    local.update {
                        it.copy(
                            confirmClearNotepad = false,
                            clearingNotepad = false,
                            problem = actionFailure(res.problem)
                        )
                    }
                }
                is ClientResult.Unavailable -> if (target == currentTarget) {
                    local.update {
                        it.copy(
                            confirmClearNotepad = false,
                            clearingNotepad = false,
                            unavailable = res.reason.description()
                        )
                    }
                }
            }
        }
    }

    private fun stopAgentTurn(agentAnchor: String?, turnId: String?) {
        val current = target ?: return
        val agentId = agentAnchor ?: peerRoot?.takeIf { local.value.titleAi } ?: return
        if (local.value.stoppingAgentTurn) return
        val effectiveTurnId = turnId ?: activeAgentTurnId
        local.update { it.copy(stoppingAgentTurn = true) }
        viewModelScope.launch {
            val result = agents.stopTurn(current.account, agentId, current.conversation, effectiveTurnId)
            if (target != current) return@launch
            when (result) {
                is ClientResult.Ready -> {
                    activeAgentTurnId = null
                    clearPeerTypingClock()
                    local.update { it.copy(peerTyping = false, stoppingAgentTurn = false) }
                }
                is ClientResult.Failed -> {
                    val notice = if (result.problem.statusName == "agent_turn_stop_refused") {
                        uiText(R.string.chat_stop_agent_refused)
                    } else {
                        failureSentence(result.problem.code, result.problem.statusName, result.problem.check)
                    }
                    local.update { it.copy(stoppingAgentTurn = false, problem = notice) }
                }
                is ClientResult.Unavailable -> {
                    local.update { it.copy(stoppingAgentTurn = false, problem = result.reason.description()) }
                }
            }
        }
    }
    private data class ActionableTarget(
        val rowId: String,
        val wireMessageId: String,
        val own: Boolean,
        val reactions: ImmutableList<ReactionCount>
    )

    private fun selected(): MessageItem? {
        val id = local.value.selectedId ?: return null
        return local.value.rows.filterIsInstance<MessageItem>().firstOrNull { it.id == id }
    }

    private fun resolveActionableTarget(rowId: String? = local.value.selectedId): ActionableTarget? {
        val id = rowId ?: return null
        return when (val item = local.value.rows.firstOrNull { it.id == id }) {
            is MessageItem -> if (
                item.delivery == null &&
                isConfirmedWireId(item.id) &&
                !item.deleted &&
                !item.placeholder &&
                !item.service
            ) {
                ActionableTarget(item.id, item.id, item.own, item.reactions)
            } else {
                null
            }
            is CardItem -> item.messageId?.takeIf(::isConfirmedWireId)?.let { wireId ->
                ActionableTarget(item.id, wireId, item.own, item.reactions)
            }
            else -> null
        }
    }
    private suspend fun validate(expected: Long, generation: Long, expectedTarget: Target): Boolean {
        current(expected, generation, expectedTarget)
        val catalog = accounts.list()
        current(expected, generation, expectedTarget)
        val value = when (catalog) {
            is ClientResult.Ready -> catalog.value
            is ClientResult.Failed -> {
                local.value = ChatState(
                    problem = failureSentence(
                        catalog.problem.code, catalog.problem.statusName, catalog.problem.check
                    ),
                    draft = local.value.draft
                )
                return false
            }
            is ClientResult.Unavailable -> {
                local.value = ChatState(
                    unavailable = uiText(R.string.ui_account_access_is_unavailable_value, catalog.reason.description()),
                    draft = local.value.draft
                )
                return false
            }
        }
        val selected = value.accounts.find { it.id == expectedTarget.account }
        val valid = value.activeId == expectedTarget.account && selected?.unlocked == true
        if (!valid) {
            val onlyLockedAccount = selected != null && !selected.unlocked && value.activeId == null
            val notice = if (onlyLockedAccount) {
                R.string.ui_private_data_is_closed
            } else {
                R.string.ui_the_active_account_changed_return_to_conversations
            }
            // Right after an unlock the same account can read as not yet open for a moment; its draft is kept so the next
            // successful read restores the timeline around the same composer text. Another active account drops it.
            val sameAccount = selected != null && (value.activeId == null || value.activeId == expectedTarget.account)
            clearTasks(republish = false)
            local.value = ChatState(problem = uiText(notice), draft = if (sameAccount) local.value.draft else "")
        }
        return valid
    }
    private fun read(forceHeaderRefresh: Boolean = false) {
        val currentTarget = target ?: return
        if (!session.status.value.isLive()) return
        val expected = ++ticket
        val generation = session.status.value.generation
        enrichmentJob?.cancel()
        // A refresh keeps the rows on screen and merges the newest page into them.
        local.update { it.copy(conversationId = currentTarget.conversation, loading = true, problem = null) }
        request = viewModelScope.launch {
            try {
                if (!validate(expected, generation, currentTarget)) return@launch
                val groupHeader = currentTarget.group?.let {
                    history.groupHeader(currentTarget.account, it, currentTarget.conversation)
                }
                current(expected, generation, currentTarget)
                if (currentTarget.group != null &&
                    (groupHeader !is ClientResult.Ready || groupHeader.value.groupId != currentTarget.group)
                ) {
                    if (!validate(expected, generation, currentTarget)) return@launch
                    local.value = ChatState(problem = uiText(R.string.ui_conversation_details_unavailable), draft = local.value.draft)
                    return@launch
                }
                val (result, header, capability) = coroutineScope {
                    val pageDeferred = async { history.page(currentTarget.account, currentTarget.conversation, null) }
                    val headerDeferred = async {
                        groupHeader ?: if (forceHeaderRefresh) {
                            history.refreshHeader(currentTarget.account, currentTarget.conversation)
                        } else {
                            history.header(currentTarget.account, currentTarget.conversation)
                        }
                    }
                    val capabilityDeferred = async { history.sendAvailability() }
                    Triple(pageDeferred.await(), headerDeferred.await(), capabilityDeferred.await())
                }
                current(expected, generation, currentTarget)
                if (!validate(expected, generation, currentTarget)) return@launch
                val facts = (header as? ClientResult.Ready)?.value
                val notepad = NotepadSpec.isNotepadId(currentTarget.conversation) || facts?.isNotepad == true
                if (currentTarget.group == null && facts?.hidden == true) {
                    viewModelScope.launch { history.ensureUnhidden(currentTarget.account, currentTarget.conversation) }
                }
                if (!dividerPlaced) unreadAtOpen = if (notepad) 0L else (facts?.unread ?: 0L)
                val initialNamed = if (notepad) {
                    UiText.Data(NotepadSpec.DEFAULT_TITLE)
                } else {
                    facts?.title?.takeIf { title -> title.isNotBlank() }?.let { title -> UiText.Data(title) }
                }
                initialNamed?.let { namedHeader = currentTarget to it }
                if (currentTarget.group == null && !notepad) {
                    peerRoot = facts?.peer
                    pendingRetry?.let { waiting ->
                        pendingRetry = null
                        if (peerRoot != null) retry(waiting)
                    }
                    facts?.peer?.let { peer ->
                        watchIdentity(currentTarget, peer)
                        loadPeerAvatar(currentTarget, peer)
                    }
                } else if (notepad) {
                    peerRoot = null
                }
                val initialAi = !notepad && facts?.ai == true
                val initialVoiceCapable = !notepad && facts?.voiceCallCapable == true
                val selfSet = linkedSetOf(
                    currentTarget.account,
                    currentTarget.account.removePrefix("principal-"),
                    "principal-" + currentTarget.account.removePrefix("principal-")
                )
                // Fail-closed trust gate for voice auto-precache until contact trust resolves (or cached accepted match).
                peerUntrusted = if (notepad || currentTarget.group != null || contacts === UnavailableContactDirectory) {
                    false
                } else {
                    val cachedAccepted = contacts.cachedContacts(currentTarget.account, ContactListScope.ACCEPTED)
                    val matchedCached = cachedAccepted?.firstOrNull { c ->
                        (facts?.peer != null && (c.root == facts.peer || c.principal == facts.peer)) ||
                            (facts?.peerPrincipalId != null && c.principal == facts.peerPrincipalId)
                    }
                    when {
                        matchedCached != null ->
                            matchedCached.requestState == ContactRequestStatus.BLOCKED ||
                                matchedCached.requestState == ContactRequestStatus.DECLINED
                        else -> true
                    }
                }
                val initialReactorMap = buildBaseReactorMap(
                    notepad = notepad,
                    peerLabel = initialNamed?.value.orEmpty(),
                    facts = facts,
                    resolvedAi = initialAi
                )
                local.update {
                    it.copy(
                        isNotepad = notepad,
                        peerName = if (notepad) null else (initialNamed?.value ?: it.peerName),
                        groupId = if (notepad) null else (groupHeader as? ClientResult.Ready)?.value?.groupId,
                        title = initialNamed ?: it.title,
                        titleAi = initialAi || it.titleAi,
                        agentVoiceCallCapable = (initialAi && initialVoiceCapable) || (it.titleAi && it.agentVoiceCallCapable),
                        reactorDirectory = if (it.reactorDirectory.isEmpty()) initialReactorMap.toPersistentMap() else it.reactorDirectory,
                        selfPrincipals = selfSet.toPersistentSet(),
                        headerProblem = when {
                            notepad -> null
                            header is ClientResult.Ready -> null
                            else -> uiText(R.string.ui_conversation_details_unavailable)
                        }
                    )
                }
                when (result) {
                    is ClientResult.Ready -> {
                        merge(result.value, expected)
                        local.update {
                            it.copy(
                                loaded = true,
                                loading = false,
                                canSend = capability is ClientResult.Ready,
                                unavailable = when (capability) {
                                    is ClientResult.Unavailable -> uiText(
                                        R.string.ui_sending_unavailable_value,
                                        capability.reason.description()
                                    )
                                    is ClientResult.Ready, is ClientResult.Failed -> null
                                },
                                problem = when (capability) {
                                    is ClientResult.Failed -> failureSentence(
                                        capability.problem.code, capability.problem.statusName, capability.problem.check
                                    )
                                    is ClientResult.Ready, is ClientResult.Unavailable -> null
                                }
                            )
                        }
                        publish()
                        if (!notepad) {
                            reconcileReadWatermark(currentTarget)
                            loadCards(currentTarget)
                            loadTasks(currentTarget)
                        }
                        reconcileInFlightSends(currentTarget)
                        sendReady = capability is ClientResult.Ready
                        if (sendReady) resendQueued()
                    }
                    is ClientResult.Failed -> local.update {
                        it.copy(
                            problem = failureSentence(
                                result.problem.code, result.problem.statusName, result.problem.check
                            )
                        )
                    }
                    is ClientResult.Unavailable -> local.update {
                        it.copy(unavailable = uiText(R.string.ui_message_history_is_unavailable))
                    }
                }
                if (!notepad && currentTarget.group == null) {
                    launchDirectEnrichment(currentTarget, expected, generation, facts)
                }
            } finally {
                finish(expected)
            }
        }
    }

    private fun loadPeerAvatar(currentTarget: Target, peer: String) {
        val key = currentTarget.account to peer
        avatars.cachedContactPath(currentTarget.account, peer)?.let { cachedPath ->
            if (target == currentTarget && local.value.peerAvatarPath != cachedPath) {
                local.update { it.copy(peerAvatarPath = cachedPath) }
            }
        }
        if (loadedAvatarKey == key && avatarJob?.isActive == true) return
        loadedAvatarKey = key
        avatarJob?.cancel()
        avatarJob = viewModelScope.launch {
            val res = avatars.getContact(currentTarget.account, peer, includeBytes = true)
            if (res is ClientResult.Ready && target == currentTarget) {
                local.update { it.copy(peerAvatarPath = res.value.localPath) }
            }
        }
    }

    private fun buildBaseReactorMap(
        notepad: Boolean,
        peerLabel: String,
        facts: ConversationHeader?,
        resolvedAi: Boolean,
        hostedAgentAnchor: String? = null
    ): LinkedHashMap<String, ReactorProfile> {
        val reactorMap = LinkedHashMap<String, ReactorProfile>()
        if (notepad || peerLabel.isEmpty()) return reactorMap
        fun putReactor(key: String?, name: String, ai: Boolean) {
            val trimmed = key?.trim()?.takeIf { it.isNotEmpty() } ?: return
            val profile = ReactorProfile(name, ai)
            reactorMap[trimmed] = profile
            val bare = trimmed.removePrefix("principal-")
            if (bare.isNotEmpty()) {
                reactorMap[bare] = profile
                reactorMap["principal-" + bare] = profile
            }
        }
        putReactor(facts?.peer, peerLabel, resolvedAi)
        putReactor(facts?.peerPrincipalId, peerLabel, resolvedAi)
        putReactor(hostedAgentAnchor, peerLabel, true)
        return reactorMap
    }

    /**
     * Resolves peer contact/agent/identity enrichment asynchronously after messages are already displayed,
     * deduplicating `contacts.contacts()` to a single read instead of blocking first-frame message rendering.
     */
    private fun launchDirectEnrichment(currentTarget: Target, expected: Long, generation: Long, facts: ConversationHeader?) {
        enrichmentJob?.cancel()
        enrichmentJob = viewModelScope.launch {
            val contactRows = if (contacts !== UnavailableContactDirectory) {
                (contacts.contacts(currentTarget.account) as? ClientResult.Ready)?.value.orEmpty()
            } else {
                emptyList()
            }
            if (expected != ticket || target != currentTarget || session.status.value.generation != generation) return@launch
            val peerAgentFacts = resolvePeerAgentFacts(currentTarget.account, facts, contactRows)
            if (expected != ticket || target != currentTarget || session.status.value.generation != generation) return@launch
            val hostedAgent = peerAgentFacts.agent
            val named = (
                facts?.title?.takeIf { title -> title.isNotBlank() }
                    ?: hostedAgent?.persona?.name?.takeIf { title -> title.isNotBlank() }
                    ?: peerAgentFacts.fallbackName?.takeIf { title -> title.isNotBlank() }
                )?.let { title -> UiText.Data(title) }
            named?.let { namedHeader = currentTarget to it }
            val resolvedAi = facts?.ai == true || peerAgentFacts.ai
            val resolvedVoiceCapable = facts?.voiceCallCapable == true || peerAgentFacts.voiceCallCapable
            history.cacheHeaderHint(
                account = currentTarget.account,
                conversation = currentTarget.conversation,
                title = named?.value,
                ai = resolvedAi
            )
            val reactorMap = buildBaseReactorMap(
                notepad = false,
                peerLabel = named?.value.orEmpty(),
                facts = facts,
                resolvedAi = resolvedAi,
                hostedAgentAnchor = hostedAgent?.anchor
            )
            fun putReactor(key: String?, name: String, ai: Boolean) {
                val trimmed = key?.trim()?.takeIf { it.isNotEmpty() } ?: return
                val profile = ReactorProfile(name, ai)
                reactorMap[trimmed] = profile
                val bare = trimmed.removePrefix("principal-")
                if (bare.isNotEmpty()) {
                    reactorMap[bare] = profile
                    reactorMap["principal-" + bare] = profile
                }
            }
            if (contacts !== UnavailableContactDirectory) {
                contactRows.forEach { c ->
                    val cName = c.name?.takeIf { it.isNotBlank() }
                    if (cName != null) {
                        putReactor(c.principal, cName, c.ai)
                        putReactor(c.root, cName, c.ai)
                    }
                }
                val matchedPeer = contactRows.firstOrNull { c ->
                    (facts?.peer != null && (c.root == facts.peer || c.principal == facts.peer)) ||
                        (facts?.peerPrincipalId != null && c.principal == facts.peerPrincipalId)
                }
                val wasUntrusted = peerUntrusted
                peerUntrusted = matchedPeer?.requestState == ContactRequestStatus.BLOCKED ||
                    matchedPeer?.requestState == ContactRequestStatus.DECLINED
                if (wasUntrusted && !peerUntrusted && references.isNotEmpty()) {
                    autoPrecacheVoiceNotes(currentTarget, references.values)
                }
            } else {
                peerUntrusted = false
            }
            local.update {
                it.copy(
                    peerName = named?.value ?: it.peerName,
                    title = named ?: it.title,
                    titleAi = resolvedAi,
                    agentVoiceCallCapable = resolvedAi && resolvedVoiceCapable,
                    reactorDirectory = reactorMap.toPersistentMap()
                )
            }
        }
    }

    /** Reply and edit; plain sends go through [enqueue]. */
    private fun compose(mode: ComposerMode) {
        val currentTarget = target ?: return
        if (session.status.value.phase != ClientPhase.OPEN || mode == ComposerMode.SEND) return
        val text = local.value.draft
        val messageId = local.value.actionTarget?.takeIf(::isConfirmedWireId) ?: return
        val revision = local.value.expectedRevision
        val operation = UUID.randomUUID().toString()
        val expected = ++ticket
        val generation = session.status.value.generation
        local.update { it.copy(sending = true, problem = null) }
        request = viewModelScope.launch {
            try {
                if (!validate(expected, generation, currentTarget)) return@launch
                val changed = if (mode == ComposerMode.REPLY) {
                    history.reply(currentTarget.account, currentTarget.conversation, messageId, text, operation)
                } else {
                    history.edit(currentTarget.account, currentTarget.conversation, messageId, text, revision, operation)
                }
                current(expected, generation, currentTarget)
                if (!validate(expected, generation, currentTarget)) return@launch
                applyUnit(changed, clearDraft = true)
                if (changed is ClientResult.Ready && mode == ComposerMode.REPLY) {
                    drafts.clear(currentTarget.account, currentTarget.conversation)
                }
            } finally {
                finish(expected)
            }
        }
    }

    /** Moves the draft into the outbox at once (boards MOB-B05, MOB-B08) and hands it to the SDK. */
    private fun enqueue() {
        val currentTarget = target ?: return
        if (session.status.value.phase != ClientPhase.OPEN) return
        val text = local.value.draft
        if (outbox.size >= OUTBOX_LIMIT) return
        val operation = UUID.randomUUID().toString()
        val id = LOCAL_PREFIX + operation
        val nowMs = clockMs()
        outbox[id] = Outgoing(
            operation,
            text,
            nowMs / 1000L,
            LocalDelivery.SENDING,
            baselineOwnIds = currentOwnIds(),
            sentAtMs = nowMs,
            anchorId = window.lastOrNull()?.id
        )
        draftJob?.cancel()
        local.update { it.copy(draft = "", problem = null) }
        syncTyping(false)
        viewModelScope.launch { drafts.clear(currentTarget.account, currentTarget.conversation) }
        publish()
        deliver(currentTarget, id)
    }

    private fun deliver(currentTarget: Target, id: String) {
        val outgoing = outbox[id] ?: return
        // A cancelled send and one blocked by a review are never sent by an automatic path, and a media send whose files
        // are gone never goes as text.
        if (outgoing.cancelled || outgoing.blocked || outgoing.mediaLost) return
        val generation = session.status.value.generation
        viewModelScope.launch {
            if (!accountStillOpen(currentTarget, generation)) return@launch
            val staged = outgoing.staged
            // Every send goes through the outbox gate, which runs it in the application scope, refuses an operation blocked by
            // a review without calling, and stores a block (or removes a delivered entry) before it answers, so neither needs
            // this screen to survive.
            val sent = if (staged.isEmpty() && outgoing.media.isEmpty()) {
                outboxStore.send(currentTarget.account, currentTarget.conversation, id, outgoing.operation) {
                    history.send(currentTarget.account, currentTarget.conversation, outgoing.text, outgoing.operation)
                }
            } else if (staged.isEmpty()) {
                ClientResult.Failed(NOT_STORED)
            } else {
                // The entry is stored before the upload starts, so its commit point finds exactly one entry to store the
                // prepares and the request in, whether or not this chat is still open then.
                // Never written back once removed: only while the row is still here under this key and neither deleting
                // nor cancelled. A removal that lands meanwhile takes the row first, so the check after the write sees it.
                val entry = queuedOf(id, outgoing)
                if (!live(id, outgoing.operation)) return@launch
                val added = outboxStore.edit(currentTarget.account, currentTarget.conversation) { list ->
                    if (list.any { it.id == id }) null else list + entry
                }
                if (added is ClientResult.Ready && added.value && !live(id, outgoing.operation)) {
                    outboxStore.update(currentTarget.account, currentTarget.conversation) { list ->
                        list.filterNot { it.id == id && it.operation == outgoing.operation }
                    }
                    return@launch
                }
                val stored = added
                if (stored !is ClientResult.Ready) {
                    (stored as? ClientResult.Failed) ?: ClientResult.Failed(NOT_STORED)
                } else {
                    // The application queue owns the upload, so it goes on when this chat closes. A lock stops it there;
                    // the send then waits in the outbox and goes again under its key once the account can act.
                    outboxStore.send(currentTarget.account, currentTarget.conversation, id, outgoing.operation) {
                        try {
                            queue.upload(
                                currentTarget.account,
                                MediaDestination(currentTarget.conversation, currentTarget.group),
                                outgoing.text,
                                staged,
                                outgoing.operation
                            ) { prepared -> commit(currentTarget, id, outgoing.operation, prepared) }
                        } catch (stopped: CancellationException) {
                            if (!currentCoroutineContext().isActive) throw stopped
                            ClientResult.Failed(ClientProblem(ClientFailureKind.UNAVAILABLE, 4, ClientOutcome.NONE, statusName = "locked"))
                        }
                    }
                }
            }
            if (target != currentTarget || generation != session.status.value.generation) {
                // A refusal that reached this screen after its generation changed (lock and unlock) still blocks the row
                // restored meanwhile; the gate stored the block already.
                if (target == currentTarget && sent is ClientResult.Failed && SendBlock.of(sent.problem) != null) {
                    markBlocked(currentTarget, outgoing.operation)
                }
                return@launch
            }
            // A send the person deletes for everyone ends in the delete, and a cancelled one stays cancelled, whatever its
            // own result was. A send already settled by an early `conversation.send.changed` event keeps that outcome.
            val currentRow = outbox[id]
            if (currentRow == null || currentRow.deleting || currentRow.cancelled ||
                currentRow.operation != outgoing.operation || currentRow.asyncSettled
            ) {
                return@launch
            }
            // Stopped on this device: the cancel sequence that asked for the stop decides the row; until its mark is
            // stored the row keeps its label.
            if (sent is ClientResult.Failed && sent.problem.statusName == MediaTransfers.STOPPED_HERE) return@launch
            when (sent) {
                is ClientResult.Ready -> {
                    if (sent.value.pending) {
                        sent.value.clientMessageId?.let { outgoing.clientMessageId = it }
                        sent.value.messageId?.let { outgoing.messageId = it }
                        val early = settledSendEvents.remove(outgoing.operation)
                        if (early != null) {
                            applySendChanged(currentTarget, early)
                        } else {
                            // Accepted asynchronously; stay cleanly in SENDING until conversation.send.changed or send.status.
                            outgoing.delivery = LocalDelivery.SENDING
                            publish()
                            scheduleAsyncStatusReconcile(currentTarget, id, outgoing.operation)
                        }
                    } else {
                        cancelOnlineRetry(id)
                        settledSendEvents.remove(outgoing.operation)
                        outgoing.delivered = true
                        outgoing.asyncSettled = true
                        outgoing.deliveredAtTicket = ticket
                        sent.value.messageId?.let { outgoing.messageId = it }
                        sent.value.clientMessageId?.let { outgoing.clientMessageId = it }
                        if (staged.isNotEmpty()) recentlySent[id] = outgoing
                        reconcileTextOutbox()
                        // The sent state lives on the bubble; no progress line is raised, and a failure line from an earlier send ends.
                        local.update { it.copy(deliveryNotice = null) }
                        publish()
                        channel.send(ChatEvent.Sent)
                        if (request?.isActive == true) needsRefresh = true else read()
                    }
                }
                is ClientResult.Unavailable -> {
                    // Sending is not available here at all: give the words back to the composer.
                    cancelOnlineRetry(id)
                    outbox.remove(id)
                    local.update {
                        it.copy(
                            draft = it.draft.ifEmpty { outgoing.text },
                            unavailable = uiText(R.string.ui_sending_unavailable_draft_kept)
                        )
                    }
                    publish()
                }
                is ClientResult.Failed -> {
                    val code = MediaRefusals.code(sent.problem)
                    val block = SendBlock.of(sent.problem, peerRoot)
                    if (block == null && staged.isNotEmpty() && code == "expired" && !outgoing.expiredRetried) {
                        // The prepare outlived its deadline. A new operation is allowed only when the old one never left
                        // (no prepares or request recorded), or when its cancel left a prepare `fenced`. Otherwise an earlier
                        // try may have reached the chat: the row keeps its key and says the send was stopped.
                        // One decision per entry at a time, holding the send's lock from its first read to the store
                        // write of the new key or of "Sending stopped.".
                        if (outgoing.deciding) return@launch
                        outgoing.deciding = true
                        val next = UUID.randomUUID().toString()
                        var stored = false
                        val decision = try {
                            queue.retireForNewKey(
                                currentTarget.account,
                                outgoing.operation,
                                prepares = { outbox[id]?.takeIf { it === outgoing }?.prepares }
                            ) { decided -> stored = storeDecision(currentTarget, id, outgoing.operation, decided, next) }
                        } finally {
                            outgoing.deciding = false
                        }
                        // A delete for everyone confirmed meanwhile owns the row: the minted key never sends, and the row is
                        // not turned into "Sending stopped." (the delete re-reads the entry and runs on its new key).
                        if (target != currentTarget || outbox[id] !== outgoing || outgoing.deleting) return@launch
                        when {
                            decision == null -> return@launch
                            decision == NewKey.ALLOWED && stored -> Unit
                            decision == NewKey.STAY && stored -> {
                                outgoing.stopped = true
                                outgoing.delivery = LocalDelivery.FAILED
                                outgoing.reason = null
                                publish()
                                return@launch
                            }
                            else -> {
                                // No answer, or the decision could not be stored: the key and the row stay as they were;
                                // the next open asks again.
                                outgoing.delivery = LocalDelivery.QUEUED
                                outgoing.uncertain = true
                                publish()
                                return@launch
                            }
                        }
                        outbox[id] = outgoing.copy(operation = next).also {
                            it.expiredRetried = true
                            it.delivery = LocalDelivery.SENDING
                        }
                        publish()
                        deliver(currentTarget, id)
                        return@launch
                    }
                    // `authority_unavailable` on a media send is usually a connection the app lost in the background:
                    // it waits and goes again. Only a second refusal while connected shows the card hint.
                    val authority = block == null && staged.isNotEmpty() && code == AUTHORITY_UNAVAILABLE
                    if (authority) outgoing.authorityRefusals++
                    val needsCard = authority && outgoing.authorityRefusals >= 2 && workable()
                    // Another run of the same key is still admitted (a send the app left in the background goes on in the
                    // SDK): it is waited for, a bounded time, never shown as "Not sent" at once.
                    val busy = block == null && staged.isNotEmpty() && SendRefusals.reconcile(sent.problem)
                    if (busy) outgoing.busyWaits++ else outgoing.busyWaits = 0
                    val busyWait = if (busy) RECONCILE_WAITS_MS.getOrNull(outgoing.busyWaits - 1) else null
                    val online = network.isOnline()
                    val deterministic = isDeterministicSendRefusal(sent.problem)
                    val transientText = !deterministic && block == null && staged.isEmpty() && (
                        sent.problem.outcome == ClientOutcome.UNKNOWN ||
                            sent.problem.kind == ClientFailureKind.UNAVAILABLE ||
                            sent.problem.statusName in TRANSIENT_TEXT_RETRY ||
                            sent.problem.check in TRANSIENT_TEXT_RETRY
                        )
                    val onlineTextRetryWait = if (transientText && online && workable()) {
                        ONLINE_RETRY_DELAYS_MS.getOrNull(outgoing.onlineRetries)
                    } else {
                        null
                    }
                    if (onlineTextRetryWait != null) outgoing.onlineRetries++
                    val mediaOffline = !deterministic && staged.isNotEmpty() && (
                        sent.problem.kind == ClientFailureKind.UNAVAILABLE ||
                            sent.problem.statusName in OFFLINE ||
                            code in MEDIA_WAITING ||
                            SendRefusals.noAnswer(sent.problem)
                        )
                    val offline = !deterministic && block == null && !needsCard && (
                        busyWait != null ||
                            onlineTextRetryWait != null ||
                            (!online && (sent.problem.kind == ClientFailureKind.UNAVAILABLE || sent.problem.statusName in OFFLINE)) ||
                            mediaOffline
                        )
                    val problem = sent.problem
                    clientDebugEvent(
                        listOf(
                            "chat.send",
                            if (offline) "queued" else "failed",
                            "media:" + staged.size,
                            "kind:" + problem.kind,
                            "code:" + problem.code,
                            "status:" + problem.statusName,
                            "check:" + problem.check,
                            "outcome:" + problem.outcome
                        ).joinToString("/")
                    )
                    outgoing.delivery = if (offline) LocalDelivery.QUEUED else LocalDelivery.FAILED
                    // A media send is "Not sent" for certain only on a refusal raised before any delivery; every other
                    // failure keeps its key, so a retry lets the SDK reconcile it instead of sending it twice.
                    val certain = if (staged.isEmpty()) {
                        deterministic || sent.problem.outcome != ClientOutcome.UNKNOWN
                    } else {
                        SendRefusals.isDefinite(code) && !busy
                    }
                    if (staged.isNotEmpty() && !certain) outgoing.uncertain = true
                    outgoing.definite = !(offline && staged.isNotEmpty()) && certain
                    outgoing.reason = code
                    // A send refused until the identity is reviewed stays as a failed bubble with its text, however the refusal
                    // was classified. The gate stored the block before this answer came, so nothing sends it again by itself,
                    // before or after the review, after a reopen, unlock or relaunch: only the person's resend after the review.
                    // Its prepares are held, so no automatic media resume takes them either.
                    outgoing.blocked = block != null
                    if (block != null) {
                        cancelOnlineRetry(id)
                        queue.hold(currentTarget.account, outgoing.prepares, true)
                        blockedByIdentity(currentTarget, block)
                    }
                    if (onlineTextRetryWait != null) {
                        scheduleOnlineRetry(currentTarget, id, onlineTextRetryWait)
                    }
                    if (busyWait != null) {
                        viewModelScope.launch {
                            delay(busyWait)
                            if (target == currentTarget && outbox[id]?.delivery == LocalDelivery.QUEUED) retry(id)
                        }
                    }
                    if (authority && offline && workable()) {
                        // Connected already: one more try shortly tells a lost connection from a contact without a home node.
                        viewModelScope.launch {
                            delay(AUTHORITY_RETRY_MS)
                            if (target == currentTarget && outbox[id]?.delivery == LocalDelivery.QUEUED) retry(id)
                        }
                    }
                    local.update {
                        it.copy(
                            problem = when {
                                block != null -> null
                                offline -> null
                                staged.isNotEmpty() && code == "cancelled" -> null
                                staged.isNotEmpty() -> mediaFailure(sent.problem, mediaLimits.maxDevices, local.value.title)
                                    ?: sendFailure(sent.problem)
                                else -> sendFailure(sent.problem)
                            },
                            deliveryNotice = if (offline || block != null || staged.isNotEmpty()) null else failedNotice(sent.problem)
                        )
                    }
                    publish()
                }
            }
        }
    }

    /**
     * A refusal that reached this screen after its generation changed (lock and unlock) blocks every row of that operation,
     * including the copy restored after the unlock. The outbox gate stored the block already.
     */
    private fun markBlocked(currentTarget: Target, operation: String) {
        var changed = false
        for (outgoing in outbox.values) {
            if (outgoing.operation != operation) continue
            outgoing.blocked = true
            outgoing.delivery = LocalDelivery.FAILED
            queue.hold(currentTarget.account, outgoing.prepares, true)
            changed = true
        }
        if (changed) publish()
    }

    private fun retry(id: String, automatic: Boolean = false) {
        val currentTarget = target ?: return
        deleteJob(id)?.let { job ->
            // A delete for everyone is tried again as a delete, never as a send.
            if (job.outcome != DeleteOutcome.WORKING) queue.retryDelete(currentTarget.account, job.operation)
            return
        }
        val outgoing = outbox[id] ?: return
        if (outgoing.delivery == LocalDelivery.SENDING || session.status.value.phase != ClientPhase.OPEN) return
        if (!automatic) {
            cancelOnlineRetry(id)
            outgoing.onlineRetries = 0
        }
        if (outgoing.blocked) {
            // A blocked send is resent only after the identity change was accepted. While the state is changed, or not read yet,
            // the tap sends nothing: it shows the composer prompt and opens the review, or reads the status first and sends
            // only if that read is not changed. A read that fails keeps the send held.
            val root = peerRoot
            when (local.value.identityState) {
                IdentityState.CHANGED -> holdBlocked()
                IdentityState.UNKNOWN -> if (root == null) {
                    if (currentTarget.group != null) {
                        // No peer identity to read (not a direct chat): the explicit tap sends, and the SDK stays the gate.
                        resend(currentTarget, id)
                    } else {
                        // A direct chat whose header has not named the peer yet: nothing is sent before the identity can be read.
                        pendingRetry = id
                        if (request?.isActive == true) needsRefresh = true else read()
                    }
                } else {
                    readIdentity(currentTarget, root, afterAccept = false) { read ->
                        if (read == null || read == IdentityState.CHANGED) holdBlocked() else resend(currentTarget, id)
                    }
                }
                else -> resend(currentTarget, id)
            }
            return
        }
        resend(currentTarget, id)
    }

    /** A blocked send that may not go yet: the composer prompt shows, and the review opens once a change is known. */
    private fun holdBlocked() {
        local.update { it.copy(identityState = IdentityState.CHANGED, sendBlocked = true) }
        openReview()
    }

    private fun resend(currentTarget: Target, id: String) {
        val outgoing = outbox[id] ?: return
        if (outgoing.delivery == LocalDelivery.SENDING || session.status.value.phase != ClientPhase.OPEN) return
        // A media retry keeps the operation id, so the SDK reconciles an earlier try instead of delivering twice; only a
        // send cancelled before its request left starts again under a new one. A text send refused for certain does too.
        // A send stopped by this device without proof that it never left is not sent again; it ends by a delete for
        // everyone or is removed from this phone.
        if (outgoing.stopped || outgoing.mediaLost) return
        if (outgoing.cancelled) {
            sendAgain(id)
            return
        }
        val text = outgoing.staged.isEmpty() && outgoing.media.isEmpty()
        if (outgoing.blocked && !text) {
            // The refused key of a media send is never sent again; its new key comes only from the new-key procedure.
            resendBlockedMedia(currentTarget, id, outgoing)
            return
        }
        // A blocked text send is a definite non-send whose key is never sent again: it always gets a new one.
        val oldOperation = outgoing.operation
        val fresh = text && (outgoing.definite || outgoing.blocked)
        val again = if (fresh) outgoing.copy(operation = UUID.randomUUID().toString()) else outgoing
        if (fresh && oldOperation != again.operation) {
            viewModelScope.launch(NonCancellable) {
                outboxStore.completePending(currentTarget.account, currentTarget.conversation, oldOperation)
            }
        }
        again.delivery = LocalDelivery.SENDING
        again.blocked = false
        again.cancelled = false
        again.paused = false
        again.reason = null
        again.authorityRefusals = outgoing.authorityRefusals
        again.prepares = if (fresh) emptyList() else outgoing.prepares
        again.body = if (fresh) null else outgoing.body
        again.uncertain = !fresh && outgoing.uncertain
        again.busyWaits = outgoing.busyWaits
        again.onlineRetries = outgoing.onlineRetries
        again.asyncSettled = false
        again.clientMessageId = if (fresh) null else outgoing.clientMessageId
        settledSendEvents.remove(again.operation)
        if (fresh) again.fraction = null
        outbox[id] = again
        publish()
        deliver(currentTarget, id)
    }

    private fun resendQueued() {
        // Nothing goes while the account cannot act; a send the person paused stays paused until they resume it.
        if (!workable()) return
        outbox.entries.filter {
            val send = it.value
            !send.delivered && send.delivery == LocalDelivery.QUEUED && !send.paused && !send.deleting &&
                !send.cancelled && !send.mediaLost && !send.blocked
        }.forEach {
            retry(
                it.key,
                automatic = true
            )
        }
    }

    private fun scheduleOnlineRetry(currentTarget: Target, id: String, waitMs: Long) {
        cancelOnlineRetry(id)
        onlineRetryJobs[id] = viewModelScope.launch {
            delay(waitMs)
            onlineRetryJobs.remove(id)
            val row = outbox[id] ?: return@launch
            if (target == currentTarget && row.delivery == LocalDelivery.QUEUED &&
                !row.paused && !row.deleting && !row.cancelled && !row.blocked && workable()
            ) {
                retry(id, automatic = true)
            }
        }
    }

    private fun cancelOnlineRetry(id: String) {
        onlineRetryJobs.remove(id)?.cancel()
        statusPollJobs.remove(id)?.cancel()
    }

    private fun cancelAllOnlineRetries() {
        onlineRetryJobs.values.forEach { it.cancel() }
        onlineRetryJobs.clear()
        statusPollJobs.values.forEach { it.cancel() }
        statusPollJobs.clear()
    }

    private fun reconcileInFlightSends(currentTarget: Target) {
        for ((id, row) in outbox) {
            if (!row.delivered && !row.asyncSettled && !row.deleting && !row.cancelled && row.delivery == LocalDelivery.SENDING) {
                if (statusPollJobs[id]?.isActive != true) {
                    scheduleAsyncStatusReconcile(currentTarget, id, row.operation)
                }
            }
        }
    }

    private fun scheduleAsyncStatusReconcile(currentTarget: Target, id: String, operation: String) {
        statusPollJobs.remove(id)?.cancel()
        val generation = session.status.value.generation
        statusPollJobs[id] = viewModelScope.launch {
            try {
                for (waitMs in ASYNC_STATUS_POLL_DELAYS_MS) {
                    if (waitMs > 0L) delay(waitMs)
                    val row = outbox[id]
                    if (row == null || row.operation != operation || row.delivered || row.asyncSettled ||
                        row.deleting || row.cancelled || target != currentTarget ||
                        generation != session.status.value.generation
                    ) {
                        return@launch
                    }
                    val status = history.sendStatus(currentTarget.account, operation)
                    if (target != currentTarget || generation != session.status.value.generation) return@launch
                    if (status is ClientResult.Unavailable) return@launch
                    val info = (status as? ClientResult.Ready)?.value ?: continue
                    val currentRow = outbox[id]
                    if (currentRow == null || currentRow.operation != operation || currentRow.delivered || currentRow.asyncSettled) {
                        return@launch
                    }
                    when {
                        info.phase == "failed" || (info.cancelled && info.delivered != true) -> {
                            applySendChanged(
                                currentTarget,
                                SendChangedSignal(
                                    operationId = operation,
                                    clientMessageId = currentRow.clientMessageId,
                                    conversationId = currentTarget.conversation,
                                    deliveryState = SendDeliveryState.FAILED,
                                    messageId = info.messageId,
                                    errorCode = info.errorCode ?: if (info.cancelled) "cancelled" else null
                                )
                            )
                            return@launch
                        }
                        info.delivered == true || info.phase == "completed" -> {
                            if (!info.messageId.isNullOrEmpty()) {
                                applySendChanged(
                                    currentTarget,
                                    SendChangedSignal(
                                        operationId = operation,
                                        clientMessageId = currentRow.clientMessageId,
                                        conversationId = currentTarget.conversation,
                                        deliveryState = SendDeliveryState.SUBMITTED,
                                        messageId = info.messageId
                                    )
                                )
                            } else if (request?.isActive == true) {
                                needsRefresh = true
                            } else {
                                read()
                            }
                            return@launch
                        }
                    }
                }
            } finally {
                if (statusPollJobs[id] == coroutineContext[Job]) {
                    statusPollJobs.remove(id)
                }
            }
        }
    }

    /**
     * The commit point of a media send, holding its lock (the queue takes it): the stored entry is read again and, only
     * when exactly one entry matches and it is neither cancelled, deleting nor blocked, the prepares, their generations and the
     * exact request are stored in it in one write. The row in memory changes only from that write's result. An entry blocked
     * by a review answers the review's refusal, so its `conversation.send` is never issued and the row shows the block.
     */
    private suspend fun commit(to: Target, id: String, operation: String, sent: PreparedSend): ClientResult<Unit> {
        var refused = false
        var blocked = false
        val written = outboxStore.edit(to.account, to.conversation) { list ->
            val entry = list.singleOrNull { it.id == id && it.operation == operation }
            when {
                entry == null || list.count { it.id == id && it.operation == operation } != 1 -> null
                entry.cancelled || entry.deleting -> {
                    refused = true
                    null
                }
                entry.blocked -> {
                    blocked = true
                    null
                }
                else -> list.map {
                    if (it === entry) it.copy(prepares = sent.prepares, generations = sent.generations, body = sent.body) else it
                }
            }
        }
        return when {
            written is ClientResult.Ready && written.value -> {
                withContext(Dispatchers.Main.immediate) {
                    outbox[id]?.takeIf { it.operation == operation }?.let {
                        it.prepares = sent.prepares
                        it.generations = sent.generations
                        it.body = sent.body
                        if (target == to) publish()
                    }
                }
                ClientResult.Ready(Unit)
            }
            written is ClientResult.Ready -> ClientResult.Failed(
                when {
                    refused -> STOPPED
                    blocked -> REVIEW_PENDING
                    else -> NOT_STORED
                }
            )
            written is ClientResult.Failed -> written
            else -> ClientResult.Failed(NOT_STORED)
        }
    }

    /**
     * Stores the new-key decision, still holding the send's lock: a new key replaces the old one (prepares and request
     * cleared) in one write; "stay" stores "Sending stopped.". True when the write completed.
     */
    private suspend fun storeDecision(to: Target, id: String, operation: String, decision: NewKey, next: String): Boolean {
        if (decision == NewKey.UNKNOWN) return false
        val written = outboxStore.edit(to.account, to.conversation) { list ->
            val entry = list.singleOrNull { it.id == id && it.operation == operation } ?: return@edit null
            list.map {
                when {
                    it !== entry -> it
                    decision == NewKey.ALLOWED -> it.copy(
                        operation = next,
                        prepares = emptyList(),
                        generations = emptyList(),
                        body = null,
                        cancelled = false,
                        blocked = false
                    )
                    else -> it.copy(stopped = true)
                }
            }
        }
        return written is ClientResult.Ready && written.value
    }

    /**
     * Cancel of a send whose request was not issued (the local cancel sequence, in the queue's scope): the stop is asked
     * for, the choice is stored, and only then does the row read "Cancelled". If the commit point stored prepares first,
     * the person is offered the delete for everyone instead.
     */
    private fun cancelLocally(id: String, outgoing: Outgoing) {
        val currentTarget = target ?: return
        if (outgoing.deciding) return
        outgoing.deciding = true
        val operation = outgoing.operation
        viewModelScope.launch {
            val mark = try {
                queue.cancelPending(currentTarget.account, operation) { markCancelled(currentTarget, id, operation) }
            } finally {
                outgoing.deciding = false
            }
            if (mark == PendingMark.ISSUED && target == currentTarget) local.update { it.copy(cancelSend = id) }
        }
    }

    /** The second step of the local cancel, holding the send's lock: read the entry again, then store "cancelled". */
    private suspend fun markCancelled(to: Target, id: String, operation: String): PendingMark {
        var found = false
        var issued = false
        val written = outboxStore.edit(to.account, to.conversation) { list ->
            val entry = list.singleOrNull { it.id == id && it.operation == operation } ?: return@edit null
            found = true
            when {
                entry.issued -> {
                    issued = true
                    null
                }
                entry.cancelled -> null
                else -> list.map { if (it === entry) it.copy(cancelled = true, paused = false) else it }
            }
        }
        val mark = when {
            issued -> PendingMark.ISSUED
            written !is ClientResult.Ready -> PendingMark.FAILED
            found -> PendingMark.MARKED
            else -> PendingMark.GONE
        }
        val erase = withContext(Dispatchers.Main.immediate) {
            val row = outbox[id]?.takeIf { it.operation == operation } ?: return@withContext emptyList()
            if (mark == PendingMark.ISSUED) return@withContext emptyList()
            row.cancelled = true
            row.paused = false
            row.delivery = LocalDelivery.FAILED
            row.definite = true
            // Not stored: the stop holds in this process only, and the row offers no "Send again".
            if (mark != PendingMark.MARKED) row.markFailed = true
            if (target == to) publish()
            if (mark != PendingMark.MARKED) row.staged.map { it.file } else emptyList()
        }
        // The staged files of an unstored cancel go, so a copy restored later is inert.
        if (erase.isNotEmpty()) withContext(Dispatchers.IO) { erase.forEach { it.delete() } }
        return mark
    }

    /** "Delete" on a send whose request was not issued: the entry is erased, then its prepares are cancelled. */
    private fun discardLocally(id: String, outgoing: Outgoing) {
        val currentTarget = target ?: return
        if (outgoing.deciding) return
        outgoing.deciding = true
        val operation = outgoing.operation
        viewModelScope.launch {
            val mark = try {
                queue.cancelPending(currentTarget.account, operation) {
                    var issued = false
                    val written = outboxStore.edit(currentTarget.account, currentTarget.conversation) { list ->
                        val entry = list.singleOrNull { it.id == id && it.operation == operation } ?: return@edit null
                        if (entry.issued) {
                            issued = true
                            null
                        } else {
                            list - entry
                        }
                    }
                    val mark = when {
                        issued -> PendingMark.ISSUED
                        written is ClientResult.Ready -> PendingMark.MARKED
                        else -> PendingMark.FAILED
                    }
                    if (mark == PendingMark.MARKED) {
                        withContext(Dispatchers.Main.immediate) {
                            outbox[id]?.takeIf { it.operation == operation }?.let { removed ->
                                outbox.remove(id)
                                val files = removed.staged.map { it.file }
                                viewModelScope.launch(Dispatchers.IO + NonCancellable) { files.forEach { it.delete() } }
                                if (target == currentTarget) publish()
                            }
                        }
                    }
                    mark
                }
            } finally {
                outgoing.deciding = false
            }
            if (mark == PendingMark.ISSUED && target == currentTarget) local.update { it.copy(cancelSend = id) }
        }
    }

    /**
     * "Send again" on a cancelled send that was never issued: holding the old key's lock, a stop still running is settled,
     * then one store write gives the entry a new key and clears "cancelled"; the staged files stay and it goes again.
     */
    private fun sendAgain(id: String) {
        val currentTarget = target ?: return
        val outgoing = outbox[id]?.takeIf { it.cancelled && !it.issued && !it.markFailed && it.staged.isNotEmpty() } ?: return
        if (outgoing.deciding || session.status.value.phase != ClientPhase.OPEN) return
        outgoing.deciding = true
        val old = outgoing.operation
        val next = UUID.randomUUID().toString()
        viewModelScope.launch {
            val minted = try {
                queue.restartCancelled(currentTarget.account, old) {
                    val written = outboxStore.edit(currentTarget.account, currentTarget.conversation) { list ->
                        val entry = list.singleOrNull { it.id == id && it.operation == old && it.cancelled && !it.issued }
                            ?: return@edit null
                        list.map {
                            if (it === entry) {
                                it.copy(operation = next, cancelled = false, prepares = emptyList(), generations = emptyList(), body = null)
                            } else {
                                it
                            }
                        }
                    }
                    written is ClientResult.Ready && written.value
                }
            } finally {
                outgoing.deciding = false
            }
            if (!minted || target != currentTarget || outbox[id] !== outgoing) return@launch
            outbox[id] = outgoing.copy(operation = next, delivery = LocalDelivery.SENDING).also {
                it.media = outgoing.media
                it.authorityRefusals = outgoing.authorityRefusals
            }
            publish()
            deliver(currentTarget, id)
        }
    }

    /**
     * The person's resend, after the review, of a media send blocked by it. The refused key is never sent again, and a new
     * key for a media row comes only from the new-key procedure (holding the send's lock, its prepares are cancelled by the
     * skip rule): with a `fenced` proof, or nothing prepared, one store write gives the entry its new key and clears the
     * block, and it goes; otherwise it stays "Sending stopped." under its old key. An unknown or unstored answer changes
     * nothing: the row stays blocked and the person may try again.
     */
    private fun resendBlockedMedia(currentTarget: Target, id: String, outgoing: Outgoing) {
        if (outgoing.deciding || outgoing.deleting) return
        outgoing.deciding = true
        val next = UUID.randomUUID().toString()
        viewModelScope.launch {
            var stored = false
            val decision = try {
                queue.retireForNewKey(
                    currentTarget.account,
                    outgoing.operation,
                    prepares = { outbox[id]?.takeIf { it === outgoing }?.prepares }
                ) { decided -> stored = storeDecision(currentTarget, id, outgoing.operation, decided, next) }
            } finally {
                outgoing.deciding = false
            }
            // A delete for everyone confirmed meanwhile owns the row: the minted key never sends.
            if (target != currentTarget || outbox[id] !== outgoing || outgoing.deleting) return@launch
            when {
                decision == NewKey.ALLOWED && stored -> Unit
                decision == NewKey.STAY && stored -> {
                    outgoing.stopped = true
                    outgoing.delivery = LocalDelivery.FAILED
                    outgoing.reason = null
                    publish()
                    return@launch
                }
                else -> return@launch
            }
            queue.hold(currentTarget.account, outgoing.prepares, false)
            outbox[id] = outgoing.copy(operation = next, delivery = LocalDelivery.SENDING, blocked = false).also {
                it.media = outgoing.media
                it.authorityRefusals = outgoing.authorityRefusals
            }
            publish()
            deliver(currentTarget, id)
        }
    }

    /** True while the row [id] is in the outbox under [operation], neither deleting nor cancelled. */
    private suspend fun live(id: String, operation: String): Boolean = withContext(Dispatchers.Main.immediate) {
        outbox[id]?.let { it.operation == operation && !it.deleting && !it.cancelled } == true
    }

    /** The sealed form of one outbox entry. */
    private fun queuedOf(id: String, outgoing: Outgoing) = QueuedSend(
        id,
        outgoing.operation,
        outgoing.text,
        outgoing.sentAt,
        outgoing.definite,
        outgoing.queuedMedia(),
        outgoing.paused,
        // Only a paused send keeps its percent; a running one would rewrite the sealed file on every snapshot.
        outgoing.fraction.takeIf { outgoing.paused },
        outgoing.prepares,
        false,
        outgoing.stopped,
        outgoing.body,
        // A cancel whose own write failed is still stored as cancelled by a later whole-list save (never sent again).
        outgoing.cancelled,
        outgoing.generations,
        outgoing.blocked,
        outgoing.sentAtMs
    )

    private suspend fun accountStillOpen(expectedTarget: Target, generation: Long): Boolean {
        if (target != expectedTarget || session.status.value.phase != ClientPhase.OPEN ||
            generation != session.status.value.generation
        ) {
            return false
        }
        val catalog = accounts.list() as? ClientResult.Ready ?: return false
        return catalog.value.activeId == expectedTarget.account &&
            catalog.value.accounts.any { it.id == expectedTarget.account && it.unlocked }
    }

    private fun currentOwnIds(): Set<String> = window.asSequence()
        .filterIsInstance<MessageItem>()
        .filter { it.own && !it.deleted && !it.service && it.delivery == null }
        .mapTo(HashSet()) { it.id }

    /** Merges the newest page into the window: rows from the first overlap onwards are replaced. */
    private fun merge(page: TimelinePage, readTicket: Long? = null) {
        val hadWindow = window.isNotEmpty() || local.value.loaded
        val priorIncomingIds = if (hadWindow) {
            window.asSequence()
                .filterIsInstance<MessageItem>()
                .filter { !it.own && !it.deleted && !it.service }
                .mapTo(HashSet()) { it.id }
        } else {
            emptySet()
        }
        recordSurfaceFacts(page)
        remember(page.rows)
        val mapped = page.rows.map(::itemOf)
        if (hadWindow) {
            val freshIncomingReply = page.rows.any { row ->
                row is MessageSummary && !row.own && !row.deleted && !row.service && row.id !in priorIncomingIds
            }
            if (freshIncomingReply) {
                activeAgentTurnId = null
                clearPeerTypingClock()
                if (local.value.peerTyping) local.update { it.copy(peerTyping = false) }
            }
        }
        if (window.isEmpty()) {
            window.addAll(mapped)
            older = page.older
            trailingPeerReadId = page.trailingPeerReadId
            allVisibleIncomingRead = page.allVisibleIncomingRead
            reconcileTextOutbox(readTicket)
            return
        }
        if (detached) return
        trailingPeerReadId = page.trailingPeerReadId
        allVisibleIncomingRead = page.allVisibleIncomingRead
        val ids = mapped.mapTo(HashSet(mapped.size)) { it.id }
        val overlap = window.indexOfFirst { it.id in ids }
        if (overlap < 0) {
            // More new rows than one page: the gap cannot be filled forwards, so the window restarts.
            window.clear()
            windowHlcMs.clear()
            page.rows.forEach { row -> row.hlcMs?.let { windowHlcMs[row.id] = it } }
            window.addAll(mapped)
            older = page.older
        } else {
            window.subList(overlap, window.size).clear()
            window.addAll(mapped)
        }
        reconcileTextOutbox(readTicket)
    }

    /**
     * Prunes local outbox entries whose message already landed as an own server row in [window]
     * (including `SENDING` async rows without a bound `messageId`, matched by `clientMessageId` or
     * post-send own-row baseline, and `delivered` rows retained across `read()` to avoid empty flashes).
     */
    private fun reconcileTextOutbox(readTicket: Long? = null) {
        if (outbox.isEmpty()) return
        val ownRows = window.asSequence()
            .filterIsInstance<MessageItem>()
            .filter { it.own && !it.deleted && !it.service && it.delivery == null }
            .toList()
        val usedRowIds = HashSet<String>(consumedOwnRowIds)
        val matchedIds = ArrayList<String>()
        val wireIdsByLocalId = HashMap<String, String>()
        val completedEarlyOps = ArrayList<String>()
        for ((id, outgoing) in outbox) {
            val expectedMediaCount = if (outgoing.staged.isNotEmpty()) outgoing.staged.size else outgoing.media.size
            if (outgoing.delivered) {
                val idMatch = ownRows.firstOrNull { row ->
                    row.id !in usedRowIds && (
                        (outgoing.messageId != null && row.id == outgoing.messageId) ||
                            (outgoing.clientMessageId != null && row.id == outgoing.clientMessageId)
                        )
                }
                val contentMatch = if (idMatch == null) {
                    ownRows.firstOrNull { row ->
                        row.id !in usedRowIds &&
                            row.id !in outgoing.baselineOwnIds &&
                            row.attachments.size == expectedMediaCount &&
                            (row.content as? UiText.Data)?.value == outgoing.text &&
                            (row.sentAt == null || row.sentAt >= outgoing.sentAt - RECONCILE_CLOCK_SKEW_SECS)
                    }
                } else {
                    null
                }
                val matchedRow = idMatch ?: contentMatch
                val matchedByFreshPage = readTicket != null && readTicket > outgoing.deliveredAtTicket
                if (matchedRow != null) {
                    usedRowIds.add(matchedRow.id)
                    consumedOwnRowIds.add(matchedRow.id)
                    wireIdsByLocalId[id] = matchedRow.id
                    matchedIds.add(id)
                } else if (matchedByFreshPage) {
                    outgoing.messageId?.let {
                        consumedOwnRowIds.add(it)
                        wireIdsByLocalId[id] = it
                    }
                    matchedIds.add(id)
                }
                continue
            }
            if (ownRows.isEmpty() || outgoing.deleting || outgoing.cancelled || outgoing.stopped) continue
            val boundId = outgoing.messageId
            val clientId = outgoing.clientMessageId
            if (boundId != null || clientId != null) {
                val exactIdMatch = ownRows.firstOrNull { row ->
                    row.id !in usedRowIds && (
                        (boundId != null && row.id == boundId) ||
                            (clientId != null && row.id == clientId)
                        )
                }
                if (exactIdMatch != null) {
                    usedRowIds.add(exactIdMatch.id)
                    consumedOwnRowIds.add(exactIdMatch.id)
                    wireIdsByLocalId[id] = exactIdMatch.id
                    matchedIds.add(id)
                    completedEarlyOps.add(outgoing.operation)
                    continue
                }
            }
            // Never heuristically match identity-blocked rows; baselineOwnIds + consumedOwnRowIds protect pre-existing rows.
            if (outgoing.blocked) continue
            val contentMatch = ownRows.firstOrNull { row ->
                row.id !in usedRowIds &&
                    row.id !in outgoing.baselineOwnIds &&
                    row.attachments.size == expectedMediaCount &&
                    (row.content as? UiText.Data)?.value == outgoing.text &&
                    (row.sentAt == null || row.sentAt >= outgoing.sentAt - RECONCILE_CLOCK_SKEW_SECS)
            }
            if (contentMatch != null) {
                usedRowIds.add(contentMatch.id)
                consumedOwnRowIds.add(contentMatch.id)
                wireIdsByLocalId[id] = contentMatch.id
                matchedIds.add(id)
                completedEarlyOps.add(outgoing.operation)
            }
        }
        if (matchedIds.isEmpty()) return
        val currentTarget = target
        for (id in matchedIds) {
            cancelOnlineRetry(id)
            val removed = outbox.remove(id)
            val wireId = wireIdsByLocalId[id] ?: removed?.messageId
            if (removed != null && removed.staged.isNotEmpty()) {
                val stagedItems = removed.staged.toList()
                val files = stagedItems.map { it.file }
                viewModelScope.launch(Dispatchers.IO + NonCancellable) {
                    if (currentTarget != null && !wireId.isNullOrEmpty()) {
                        media.persistOutbound(currentTarget.account, currentTarget.conversation, wireId, stagedItems)
                        val persistedPaths = stagedItems.indices.mapNotNull { idx ->
                            val itemKey = wireId + "/" + idx
                            val ref = references[itemKey] ?: MediaAttachment(
                                messageId = wireId,
                                index = idx,
                                kind = MediaAttachment.kindOf(stagedItems[idx].mime, stagedItems[idx].fileName),
                                declaredMime = stagedItems[idx].mime,
                                fileName = stagedItems[idx].fileName,
                                size = stagedItems[idx].size,
                                conversation = currentTarget.conversation,
                                durationMs = stagedItems[idx].durationMs,
                                voiceNote = stagedItems[idx].voiceNote,
                                waveform = stagedItems[idx].waveform
                            )
                            media.localFile(currentTarget.account, ref)?.path?.let { itemKey to it }
                        }
                        if (persistedPaths.isNotEmpty()) {
                            withContext(Dispatchers.Main) {
                                if (target == currentTarget) {
                                    persistedPaths.forEach { (k, p) -> located[k] = p }
                                    refreshAttachments(setOf(wireId))
                                }
                            }
                        }
                    }
                    files.forEach { it.delete() }
                }
            }
        }
        if (currentTarget != null && completedEarlyOps.isNotEmpty()) {
            viewModelScope.launch(NonCancellable) {
                for (op in completedEarlyOps) {
                    outboxStore.completePending(currentTarget.account, currentTarget.conversation, op)
                }
            }
        }
        if (outbox.values.none { it.delivery == LocalDelivery.FAILED }) {
            local.update { it.copy(deliveryNotice = null, problem = null) }
        }
    }

    private fun loadOlder() {
        val currentTarget = target ?: return
        val cursor = older ?: return
        if (olderJob?.isActive == true || session.status.value.phase != ClientPhase.OPEN) return
        local.update { it.copy(loadingOlder = true) }
        val generation = session.status.value.generation
        olderJob = viewModelScope.launch {
            try {
                val result = history.page(currentTarget.account, currentTarget.conversation, cursor)
                if (target != currentTarget || generation != session.status.value.generation) return@launch
                when (result) {
                    is ClientResult.Ready -> {
                        recordSurfaceFacts(result.value)
                        val known = window.mapTo(HashSet(window.size)) { it.id }
                        remember(result.value.rows)
                        window.addAll(0, result.value.rows.map(::itemOf).filter { it.id !in known })
                        older = result.value.older
                        if (window.size > WINDOW) {
                            window.subList(WINDOW, window.size).clear()
                            detached = true
                        }
                        publish()
                    }
                    is ClientResult.Failed -> local.update {
                        it.copy(
                            problem = failureSentence(
                                result.problem.code, result.problem.statusName, result.problem.check
                            )
                        )
                    }
                    is ClientResult.Unavailable -> older = null
                }
            } finally {
                if (target == currentTarget) local.update { it.copy(loadingOlder = false) }
            }
        }
    }

    /** Marks the newest incoming message, call summary, or trailing hidden peer row (`task`/`surface`) as read. */
    private fun shown(id: String) {
        val currentTarget = target ?: return
        val isTrailingSurfaceOrTask = id.startsWith(TASK_PREFIX) ||
            id.startsWith(STANDALONE_APPROVAL_PREFIX) ||
            local.value.rows.any { (it is CardItem || it is TaskItem) && it.id == id }
        val index = window.indexOfFirst { it.id == id }
        if (index < 0 && !isTrailingSurfaceOrTask) return
        if (detached && index == window.lastIndex && index >= 0) {
            // Back at the newest loaded row of a trimmed window: start again from the newest page.
            detached = false
            window.clear()
            older = null
            read()
            return
        }
        lastShownId = id
        if (markRefused || !session.status.value.isLive()) return
        val searchFrom = if (index >= 0) index else window.lastIndex
        val atIncomingTail = !detached && (
            isTrailingSurfaceOrTask ||
                ((index + 1)..window.lastIndex).none { window[it].isIncomingReadable() }
            )
        val incomingIndex = if (searchFrom >= 0) {
            (searchFrom downTo 0).firstOrNull { window[it].isIncomingReadable() }
        } else {
            null
        }
        if (atIncomingTail && trailingPeerReadId != null) {
            markTrailingPeerReadIfNeeded(currentTarget, incomingIndex?.let { window[it].id })
            return
        }
        val validIncomingIndex = incomingIndex ?: return
        val incoming = window[validIncomingIndex]
        val marked = lastMarked?.let { last -> window.indexOfFirst { it.id == last } } ?: -1
        if (marked >= validIncomingIndex) return
        val fallback = if (incoming is CallItem) fallbackReadAnchor(validIncomingIndex) else null
        val generation = session.status.value.generation
        lastMarked = incoming.id
        viewModelScope.launch {
            val result = markReadWithBackpressureRetry(currentTarget.account, currentTarget.conversation, incoming.id)
            if (target != currentTarget || generation != session.status.value.generation) return@launch
            when (result) {
                is ClientResult.Ready -> {
                    confirmMarked(incoming.id)
                    if (atIncomingTail) allVisibleIncomingRead = true
                }
                is ClientResult.Unavailable -> {
                    clientDebugEvent("chat.mark_read.unavailable:" + result.reason.name)
                    if (lastMarked == incoming.id) lastMarked = lastConfirmedMarked
                    markRefused = true
                }
                is ClientResult.Failed -> {
                    val code = if (result.problem.isAccountCommandBackpressure) {
                        ClientProblem.ACCOUNT_COMMAND_BACKPRESSURE
                    } else {
                        result.problem.statusName ?: result.problem.check ?: ("code_" + result.problem.code)
                    }
                    clientDebugEvent("chat.mark_read.failed:" + code)
                    if (fallback != null && shouldFallbackCallRead(result.problem)) {
                        val fallbackResult = markReadWithBackpressureRetry(
                            currentTarget.account,
                            currentTarget.conversation,
                            fallback.id
                        )
                        if (target != currentTarget || generation != session.status.value.generation) return@launch
                        when (fallbackResult) {
                            is ClientResult.Ready -> {
                                confirmMarked(fallback.id)
                                if (atIncomingTail) allVisibleIncomingRead = true
                            }
                            is ClientResult.Unavailable -> {
                                clientDebugEvent("chat.mark_read.fallback_unavailable:" + fallbackResult.reason.name)
                                if (lastMarked == incoming.id) lastMarked = lastConfirmedMarked
                                markRefused = true
                            }
                            is ClientResult.Failed -> {
                                val fallbackCode = fallbackResult.problem.statusName
                                    ?: fallbackResult.problem.check
                                    ?: ("code_" + fallbackResult.problem.code)
                                clientDebugEvent("chat.mark_read.fallback_failed:" + fallbackCode)
                                if (lastMarked == incoming.id) lastMarked = lastConfirmedMarked
                            }
                        }
                    } else if (lastMarked == incoming.id) {
                        lastMarked = lastConfirmedMarked
                    }
                }
            }
        }
    }

    private fun reconcileReadWatermark(currentTarget: Target) {
        if (detached || markRefused || !session.status.value.isLive()) return
        lastShownId?.let(::shown)
        if (!detached && (allVisibleIncomingRead || window.none { it.isIncomingReadable() })) {
            markTrailingPeerReadIfNeeded(currentTarget, window.lastOrNull { it.isIncomingReadable() }?.id)
        }
    }

    private suspend fun markReadWithBackpressureRetry(account: String, conversation: String, messageId: String): ClientResult<Unit> {
        var attempt = 0
        while (true) {
            val result = withContext(NonCancellable) {
                history.markRead(account, conversation, messageId)
            }
            val isTransient = result is ClientResult.Failed && (
                result.problem.isAccountCommandBackpressure ||
                    result.problem.statusName == SendRefusals.NETWORKING_PENDING ||
                    result.problem.check == SendRefusals.NETWORKING_PENDING
                )
            if (isTransient && attempt < MARK_READ_BACKPRESSURE_DELAYS_MS.size) {
                delay(MARK_READ_BACKPRESSURE_DELAYS_MS[attempt])
                attempt++
                continue
            }
            return result
        }
    }

    /**
     * Call summary rows carry `hlc = 0` in the SDK's shared identity, so `message.receipt.read` can be refused when
     * an earlier read cursor has a higher order key. Advancing the local read cursor to the earliest subsequent own
     * non-deleted message clears the stale unread count without marking unseen incoming rows.
     */
    private fun fallbackReadAnchor(callIndex: Int): MessageItem? = ((callIndex + 1)..window.lastIndex).asSequence()
        .map { window[it] }
        .takeWhile { !it.isIncomingReadable() }
        .firstOrNull { it is MessageItem && it.own && !it.deleted } as? MessageItem

    private fun markTrailingPeerReadIfNeeded(currentTarget: Target, latestIncomingVisibleId: String? = null) {
        if (markRefused || !session.status.value.isLive() || detached) return
        val trailingId = trailingPeerReadId ?: return
        if (lastMarkedTrailingId == trailingId || lastMarked == trailingId || lastConfirmedMarked == trailingId) return
        val generation = session.status.value.generation
        lastMarkedTrailingId = trailingId
        latestIncomingVisibleId?.let { visibleId ->
            val next = window.indexOfFirst { it.id == visibleId }
            val current = lastMarked?.let { last -> window.indexOfFirst { it.id == last } } ?: -1
            if (next > current) lastMarked = visibleId
        }
        viewModelScope.launch {
            val result = markReadWithBackpressureRetry(currentTarget.account, currentTarget.conversation, trailingId)
            if (target != currentTarget || generation != session.status.value.generation) return@launch
            when (result) {
                is ClientResult.Ready -> {
                    latestIncomingVisibleId?.let(::confirmMarked)
                    allVisibleIncomingRead = true
                }
                is ClientResult.Unavailable -> {
                    clientDebugEvent("chat.mark_read.unavailable:" + result.reason.name)
                    if (lastMarkedTrailingId == trailingId) lastMarkedTrailingId = null
                    if (latestIncomingVisibleId != null && lastMarked == latestIncomingVisibleId) {
                        lastMarked = lastConfirmedMarked
                    }
                    markRefused = true
                }
                is ClientResult.Failed -> {
                    val code = if (result.problem.isAccountCommandBackpressure) {
                        ClientProblem.ACCOUNT_COMMAND_BACKPRESSURE
                    } else {
                        result.problem.statusName ?: result.problem.check ?: ("code_" + result.problem.code)
                    }
                    clientDebugEvent("chat.mark_read.failed:" + code)
                    if (lastMarkedTrailingId == trailingId) lastMarkedTrailingId = null
                    val isTransient = result.problem.isAccountCommandBackpressure ||
                        result.problem.statusName == SendRefusals.NETWORKING_PENDING ||
                        result.problem.check == SendRefusals.NETWORKING_PENDING
                    if (!isTransient && latestIncomingVisibleId != null && latestIncomingVisibleId != trailingId) {
                        val fallbackResult = markReadWithBackpressureRetry(
                            currentTarget.account,
                            currentTarget.conversation,
                            latestIncomingVisibleId
                        )
                        if (target != currentTarget || generation != session.status.value.generation) return@launch
                        when (fallbackResult) {
                            is ClientResult.Ready -> confirmMarked(latestIncomingVisibleId)
                            is ClientResult.Unavailable -> {
                                if (lastMarked == latestIncomingVisibleId) lastMarked = lastConfirmedMarked
                                markRefused = true
                            }
                            is ClientResult.Failed -> {
                                if (lastMarked == latestIncomingVisibleId) lastMarked = lastConfirmedMarked
                            }
                        }
                    } else if (latestIncomingVisibleId != null && lastMarked == latestIncomingVisibleId) {
                        lastMarked = lastConfirmedMarked
                    }
                }
            }
        }
    }

    private fun confirmMarked(id: String) {
        val next = window.indexOfFirst { it.id == id }
        val current = lastConfirmedMarked?.let { last -> window.indexOfFirst { it.id == last } } ?: -1
        if (next >= 0 && next >= current) lastConfirmedMarked = id
        val optimistic = lastMarked?.let { last -> window.indexOfFirst { it.id == last } } ?: -1
        if (next > optimistic) lastMarked = id
    }

    /** Publishes the window plus the outbox as the timeline, and places the unread divider once. */
    private fun publish() {
        val uploads = queue.current.value
        val localEntries = ArrayList<LocalTimelineEntry>(serviceLines.size + outbox.size + 4)
        var order = 0
        serviceLines.forEach { line ->
            localEntries += LocalTimelineEntry(
                item = line.item,
                sec = line.item.sentAt ?: 0L,
                ms = line.atMs,
                anchorId = line.anchorId,
                order = order++
            )
        }
        val wireIdByLocalId = HashMap<String, String>()
        outbox.forEach { (id, outgoing) ->
            val publishedId = outgoing.messageId?.takeIf { outgoing.delivered && it.isNotEmpty() } ?: id
            if (publishedId != id) {
                wireIdByLocalId[id] = publishedId
            }
            // A local send is never a failed download: it is preparing, uploading, paused, waiting or refused.
            val account = target?.account.orEmpty()
            val live = uploads[MediaTransfers.uploadKey(account, outgoing.operation)]
            live.fraction?.let { outgoing.fraction = it }
            val status = when {
                outgoing.delivered -> AttachmentStatus.READY
                outgoing.stopped -> AttachmentStatus.STOPPED
                outgoing.cancelled -> AttachmentStatus.CANCELLED
                outgoing.paused || live is TransferState.Paused -> AttachmentStatus.PAUSED
                outgoing.delivery == LocalDelivery.SENDING && live is TransferState.Preparing -> AttachmentStatus.PREPARING
                outgoing.delivery == LocalDelivery.SENDING -> AttachmentStatus.SENDING
                outgoing.delivery == LocalDelivery.QUEUED -> AttachmentStatus.QUEUED
                else -> AttachmentStatus.UNSENT
            }
            val progress = when (status) {
                AttachmentStatus.PAUSED -> outgoing.fraction
                AttachmentStatus.PREPARING, AttachmentStatus.SENDING -> live.fraction
                else -> null
            }
            val note = if (status == AttachmentStatus.UNSENT && outgoing.staged.isNotEmpty() && !outgoing.stopped) {
                outgoing.reason?.let {
                    mediaFailure(
                        ClientProblem(ClientFailureKind.FAILED, 16, ClientOutcome.REFUSED, statusName = it),
                        mediaLimits.maxDevices,
                        local.value.title
                    )
                } ?: uiText(R.string.chat_media_send_failed)
            } else {
                null
            }
            val attachments = outgoing.staged.mapIndexed { index, staged ->
                AttachmentItem(
                    publishedId,
                    index,
                    if (staged.voiceNote) AttachmentKind.FILE else kindOf(staged.mime, staged.fileName),
                    staged.fileName,
                    staged.size,
                    stagedAspect(staged),
                    status,
                    staged.file.path,
                    staged.mime,
                    progress = progress,
                    durationMs = staged.durationMs,
                    note = note,
                    issued = outgoing.issued,
                    width = staged.width,
                    height = staged.height,
                    animatedFlag = staged.animated,
                    thumbnail = staged.thumbnail,
                    voiceNote = staged.voiceNote,
                    voicePlayed = true,
                    waveform = staged.waveform.orEmpty().toPersistentList()
                )
            }.toPersistentList()
            val item = MessageItem(
                publishedId,
                "",
                true,
                false,
                UiText.Data(outgoing.text),
                outgoing.sentAt,
                receipt = if (outgoing.delivered) Receipt.SENT else null,
                delivery = if (outgoing.delivered) null else outgoing.delivery,
                attachments = attachments,
                failure = if (outgoing.stopped) uiText(R.string.chat_media_send_stopped) else null,
                failureDetail = if (outgoing.stopped) uiText(R.string.chat_delete_everyone_maybe_reached) else null,
                local = when {
                    outgoing.stopped -> LocalRow.STOPPED
                    outgoing.cancelled -> LocalRow.CANCELLED
                    // A media send whose request may have left: only a delete for everyone removes it.
                    outgoing.issued -> LocalRow.SENT_MAYBE
                    else -> LocalRow.LOCAL
                },
                // A cancel that could not be stored erased the files: nothing to send again. A send whose files are gone
                // is never sent again either.
                canRetry = !outgoing.markFailed && !outgoing.mediaLost
            )
            localEntries += LocalTimelineEntry(
                item = item,
                sec = outgoing.sentAt,
                ms = outgoing.sentAtMs,
                anchorId = outgoing.anchorId,
                order = order++
            )
        }
        deleteRows().forEach { row ->
            localEntries += LocalTimelineEntry(
                item = row,
                sec = row.sentAt ?: 0L,
                ms = null,
                anchorId = null,
                order = order++
            )
        }
        if (!dividerPlaced && window.isNotEmpty()) {
            dividerPlaced = true
            local.update { it.copy(firstUnreadId = firstUnread()) }
        }
        val approvals = currentAgentApprovalUis()
        local.update {
            it.copy(
                rows = withTasks(
                    withCards(mergeLocalRows(window, localEntries)),
                    hasInlineAgentApprovals = approvals.isNotEmpty()
                ).toPersistentList(),
                agentApprovals = approvals,
                selectedId = it.selectedId?.let { sel -> wireIdByLocalId[sel] ?: sel },
                actionTarget = it.actionTarget?.let { act -> wireIdByLocalId[act] ?: act },
                confirmDelete = it.confirmDelete?.let { del ->
                    wireIdByLocalId[del.id]?.let { upgraded -> del.copy(id = upgraded) } ?: del
                },
                hasOlder = older != null,
                queued = !network.isOnline() && outbox.values.any { item ->
                    item.delivery == LocalDelivery.QUEUED && !item.paused && !item.deleting
                }
            )
        }
        persistOutbox()
    }

    /**
     * Merges local entries (outbox rows, delete-for-everyone rows, local service lines) chronologically into [confirmed]
     * without ever altering the relative Core-authoritative order of [confirmed].
     */
    private fun mergeLocalRows(confirmed: List<TimelineItem>, locals: List<LocalTimelineEntry>): List<TimelineItem> {
        if (locals.isEmpty()) return confirmed
        if (confirmed.isEmpty()) {
            return locals.sortedWith(LOCAL_TIMELINE_ORDER).map { it.item }
        }
        val indexById = HashMap<String, Int>(confirmed.size)
        confirmed.forEachIndexed { idx, row -> indexById[row.id] = idx }
        val sorted = locals.sortedWith(LOCAL_TIMELINE_ORDER)
        val buckets = HashMap<Int, ArrayList<TimelineItem>>()
        for (entry in sorted) {
            val minSlot = entry.anchorId?.let { anchor -> indexById[anchor]?.plus(1) } ?: 0
            var slot = confirmed.size
            for (i in minSlot until confirmed.size) {
                val row = confirmed[i]
                if (isConfirmedStrictlyAfter(row.sentAt, windowHlcMs[row.id], entry.sec, entry.ms)) {
                    slot = i
                    break
                }
            }
            buckets.getOrPut(slot) { ArrayList() }.add(entry.item)
        }
        val merged = ArrayList<TimelineItem>(confirmed.size + sorted.size)
        for (i in confirmed.indices) {
            buckets[i]?.let { merged.addAll(it) }
            merged.add(confirmed[i])
        }
        buckets[confirmed.size]?.let { merged.addAll(it) }
        return merged
    }

    private fun isConfirmedStrictlyAfter(confirmedSec: Long?, confirmedMs: Long?, localSec: Long, localMs: Long?): Boolean {
        if (confirmedMs != null && localMs != null) return confirmedMs > localMs
        val cSec = confirmedSec ?: return false
        return cSec > localSec
    }

    /**
     * Reads the sealed outbox of [next] back after open, unlock or relaunch: each send not admitted before comes back
     * queued under its original operation id and goes again once sending is available, so the SDK reconciles a send
     * that was in flight. Staged files that are gone are dropped.
     */
    private fun restoreOutbox(next: Target) {
        viewModelScope.launch {
            // A closed account's stored sends are not read: the chat restores them once the account opens.
            if (next.account !in queue.open.value || !outboxStore.readable(next.account)) return@launch
            val reconciled = outboxStore.reconcileDetailed(next.account, next.conversation, history)
            val stored = reconciled.sends
            // A send whose delete for everyone is in the journal is owned by the queue: never restored, never sent.
            val deleting = queue.deleteOperations(next.account)
            if (reconciled.pruned.isNotEmpty()) {
                val nonDeletingPruned = reconciled.pruned.filter { it.operation !in deleting }
                val prunedFiles = nonDeletingPruned.flatMap { it.media }.map { File(it.path) }
                if (prunedFiles.isNotEmpty()) {
                    viewModelScope.launch(Dispatchers.IO + NonCancellable) {
                        for (prunedRow in nonDeletingPruned) {
                            val settledId = reconciled.deliveredMessageIds[prunedRow.operation]
                            if (!settledId.isNullOrEmpty() && prunedRow.media.isNotEmpty()) {
                                val stagedItems = prunedRow.media.toPresentStagedMedia()
                                if (stagedItems.isNotEmpty()) {
                                    media.persistOutbound(next.account, next.conversation, settledId, stagedItems)
                                }
                            }
                        }
                        prunedFiles.forEach { it.delete() }
                    }
                }
            }
            if (target != next || session.status.value.phase != ClientPhase.OPEN) return@launch
            for (send in stored) {
                if (send.id in outbox || outbox.size >= OUTBOX_LIMIT) continue
                if (send.operation in deleting) continue
                if (send.deleting) {
                    // Recorded by an earlier version inside the chat outbox: the application queue owns it from now on.
                    val moved = queue.startDelete(
                        jobOf(next, send.id, send.operation, send.text, send.sentAt, send.prepares, send.body, send.media)
                    )
                    if (moved) outbox.remove(send.id)
                    continue
                }
                val staged = send.media.map { File(it.path) to it }.filter { it.first.isFile }.map { (file, item) ->
                    StagedMedia(
                        file = file,
                        fileName = item.fileName,
                        mime = item.mime,
                        width = item.width,
                        height = item.height,
                        durationMs = item.durationMs,
                        animated = item.animated,
                        thumbnail = item.thumbnail,
                        voiceNote = item.voiceNote,
                        waveform = item.waveform
                    )
                }
                val complete = staged.size == send.media.size
                // Staged files lost on a send never issued: inert, dropped with no SDK call (its prepares expire). One
                // whose request may have left stays: it can still be deleted for everyone, but is never sent again.
                if (!complete && !send.issued) continue
                // A send stored as cancelled by an older build after its prepares were stored is issued: the issued rules apply.
                val cancelled = send.cancelled && !send.issued
                val restoredDelivery = when (reconciled.states[send.operation]) {
                    ReconciledSendState.IN_FLIGHT -> LocalDelivery.SENDING
                    ReconciledSendState.FAILED -> LocalDelivery.FAILED
                    else -> LocalDelivery.QUEUED
                }
                val restoredTextDefinite = restoredDelivery == LocalDelivery.FAILED &&
                    staged.isEmpty() &&
                    send.media.isEmpty() &&
                    reconciled.errorCodes[send.operation] != SendRefusals.NETWORKING_PENDING
                outbox[send.id] = Outgoing(
                    send.operation,
                    send.text,
                    send.sentAt,
                    restoredDelivery,
                    send.definite || restoredTextDefinite,
                    if (complete) staged else emptyList(),
                    sentAtMs = send.sentAtMs
                ).also {
                    it.paused = send.paused && complete && !cancelled
                    it.fraction = send.fraction
                    it.prepares = send.prepares
                    it.generations = send.generations
                    it.body = send.body
                    it.media = send.media
                    it.stopped = send.stopped
                    it.mediaLost = !complete
                    it.cancelled = cancelled
                    if (send.stopped || cancelled || !complete) it.delivery = LocalDelivery.FAILED
                    if (cancelled) it.definite = true
                    // A send blocked by a review comes back blocked and failed, never queued, and its prepares stay held.
                    if (send.blocked) {
                        it.blocked = true
                        it.delivery = LocalDelivery.FAILED
                        queue.hold(next.account, send.prepares, true)
                    }
                }
            }
            outboxRestored = next
            for ((operation, event) in settledSendEvents.toMap()) {
                if (outbox.values.any { it.operation == operation }) applySendChanged(next, event)
            }
            watchTransfers(next)
            // Downloads that were running when the process stopped continue under their operation ids.
            queue.resumePending(next.account)
            mediaLimits = media.limits(next.account)
            reconcileTextOutbox()
            publish()
            if (sendReady) resendQueued()
        }
    }

    /**
     * Writes the outbox of the open conversation, sealed, whenever it changed (every change ends in [publish]). What the
     * store holds is known only from a write's result; a failed write is tried again at the next change. The store merges
     * the fields a commit stored, so this whole-list write never erases them.
     */
    private fun persistOutbox() {
        val current = target ?: return
        if (outboxRestored != current) return
        val snapshot = outbox.entries.filterNot { it.value.delivered }.map { (id, outgoing) -> queuedOf(id, outgoing) }
        if (snapshot == persistedOutbox || snapshot == writingOutbox) return
        writingOutbox = snapshot
        viewModelScope.launch(NonCancellable) {
            val written = outboxWrites.withLock { outboxStore.save(current.account, current.conversation, snapshot) }
            if (writingOutbox == snapshot) writingOutbox = null
            if (written is ClientResult.Ready && target == current && outboxRestored == current) persistedOutbox = snapshot
        }
    }

    /** The read-model page has no read position; the reader-scoped unread count places the divider. */
    private fun firstUnread(): String? {
        if (unreadAtOpen <= 0) return null
        var remaining = unreadAtOpen
        for (index in window.indices.reversed()) {
            val row = window[index]
            if (!row.isIncomingReadable()) continue
            remaining--
            if (remaining == 0L) return row.id
        }
        return null
    }

    private fun resetTimeline() {
        previewCancel()
        cardJob?.cancel()
        // The held cards of the leaving timeline are released; the runtime keeps no card for a screen that left.
        val leaving = target?.account
        val held = cardRefs.keys.toList()
        cardRefs.clear()
        surfaceReactions.clear()
        surfaceOwn.clear()
        tombstonedSurfaceIds.clear()
        if (leaving != null && held.isNotEmpty()) viewModelScope.launch { held.forEach { cards.dispose(leaving, it) } }
        cardStale.clear()
        inputNoticeAt.clear()
        clearTasks(republish = false)
        olderJob?.cancel()
        forwardJob?.cancel()
        forwarding = null
        closeGallery()
        references.clear()
        referenceOwn.clear()
        autoVoicePrecacheAttempted.clear()
        peerUntrusted = false
        located.clear()
        transfers.clear()
        transcribeJobs.values.forEach { it.cancel() }
        transcribeJobs.clear()
        voiceTranscriptStates.clear()
        collapsedTranscriptIds.clear()
        transferWatch?.cancel()
        transferWatch = null
        pendingViewerKey = null
        window.clear()
        windowHlcMs.clear()
        consumedOwnRowIds.clear()
        activeAgentTurnId = null
        older = null
        detached = false
        cancelAllOnlineRetries()
        outbox.clear()
        settledSendEvents.clear()
        recentlySent.clear()
        pendingDmReactions.clear()
        outboxRestored = null
        draftKnown = null
        persistedOutbox = null
        writingOutbox = null
        sendReady = false
        lastShownId = null
        lastMarked = null
        lastConfirmedMarked = null
        trailingPeerReadId = null
        lastMarkedTrailingId = null
        allVisibleIncomingRead = false
        markRefused = false
        unreadAtOpen = 0
        dividerPlaced = false
        peerRoot = null
        pendingRetry = null
        pendingChange = null
        serviceLines.clear()
        lineKeys.clear()
    }

    private fun scheduleDraftSave() {
        val currentTarget = target ?: return
        draftJob?.cancel()
        draftJob = viewModelScope.launch {
            delay(DRAFT_DEBOUNCE_MS)
            drafts.save(currentTarget.account, currentTarget.conversation, local.value.draft)
        }
    }

    /** Seals the current draft now (pause, lock, leaving the conversation). Edit text is not a draft. */
    private fun sealDraft() {
        val currentTarget = target ?: return
        draftJob?.cancel()
        val state = local.value
        if (state.composer == ComposerMode.EDIT || state.conversationId != currentTarget.conversation) {
            clientDebugEvent("chat.draft.seal.skipped")
            return
        }
        if (draftKnown != currentTarget) {
            clientDebugEvent("chat.draft.seal.unknown")
            return
        }
        val text = state.draft
        viewModelScope.launch(NonCancellable) {
            val saved = drafts.save(currentTarget.account, currentTarget.conversation, text)
            clientDebugEvent("chat.draft.seal.empty:" + text.isEmpty() + ".saved:" + (saved is ClientResult.Ready))
        }
    }

    private fun restoreDraft(next: Target) {
        viewModelScope.launch {
            val text = drafts.load(next.account, next.conversation)
            val current = target == next && session.status.value.phase == ClientPhase.OPEN
            clientDebugEvent("chat.draft.restore.found:" + (text != null) + ".current:" + current)
            if (!current) return@launch
            if (text != null && local.value.draft.isEmpty()) local.update { it.copy(draft = text) }
            if (local.value.composer != ComposerMode.EDIT) draftKnown = next
        }
    }

    /** Asks to confirm a delete of the selected message or direct card; the actions sheet closes and nothing is deleted yet. */
    private fun askDelete(scope: MessageDeleteScope) {
        val actionable = resolveActionableTarget()
        if (actionable == null) {
            local.update { it.copy(selectedId = null) }
            return
        }
        local.update { it.copy(selectedId = null, confirmDelete = DeleteConfirm(actionable.wireMessageId, scope)) }
    }

    private fun disposeDeletedCardSurface(account: String, messageId: String) {
        val matchingRefs = cardRefs.values.filter { it.messageId == messageId }.map { it.ref }
        if (matchingRefs.isEmpty()) return
        tombstonedSurfaceIds.add(messageId)
        matchingRefs.forEach { ref -> cardRefs.remove(ref) }
        viewModelScope.launch { matchingRefs.forEach { ref -> cards.dispose(account, ref) } }
    }

    private fun deleteForMe(messageId: String) = mutate(messageId) { account, conversation, id, operation ->
        history.delete(account, conversation, id, MessageDeleteScope.LOCAL, operation).also {
            if (it is ClientResult.Ready) {
                scrubLocalVoiceTranscript(id)
                disposeDeletedCardSurface(account, id)
                media.purge(account, id)
            }
        }
    }

    private fun deleteForEveryone(messageId: String) = mutate(messageId) { account, conversation, id, operation ->
        val hasMedia = references.values.any { it.messageId == id }
        val isOwnAuthor = window.asSequence().filterIsInstance<MessageItem>().firstOrNull { it.id == id }?.own
            ?: surfaceOwn[id]
            ?: cardRefs.values.firstOrNull { it.messageId == id }?.own
            ?: false
        history.delete(account, conversation, id, MessageDeleteScope.EVERYONE, operation).also {
            // A delete for everyone in an agent conversation also erases the agent's history; Retry repeats it.
            val now = target
            if (it is ClientResult.Ready && now?.account == account && now.conversation == conversation) lastErased = now to id
            if (it is ClientResult.Ready) {
                scrubLocalVoiceTranscript(id)
                disposeDeletedCardSurface(account, id)
                if (hasMedia) {
                    // The author revokes relay grants of an own message; peer delete purges local cache.
                    if (isOwnAuthor) {
                        media.revoke(account, id)
                    }
                    media.purge(account, id)
                }
            }
        }
    }

    private fun isConfirmedWireId(id: String?): Boolean =
        !id.isNullOrBlank() && !id.startsWith(LOCAL_PREFIX) && !id.startsWith(IDENTITY_LINE)

    private fun mutate(id: String?, call: suspend (String, String, String, String) -> ClientResult<Unit>) {
        val currentTarget = target ?: return
        val messageId = id?.takeIf(::isConfirmedWireId) ?: run {
            local.update { it.copy(selectedId = null) }
            return
        }
        if (session.status.value.phase != ClientPhase.OPEN || local.value.sending) return
        if (request?.isActive == true) {
            needsRefresh = true
            request?.cancel()
        }
        val operation = UUID.randomUUID().toString()
        val expected = ++ticket
        val generation = session.status.value.generation
        local.update { it.copy(sending = true, problem = null, selectedId = null) }
        request = viewModelScope.launch {
            try {
                if (!validate(expected, generation, currentTarget)) return@launch
                val result = call(currentTarget.account, currentTarget.conversation, messageId, operation)
                current(expected, generation, currentTarget)
                if (!validate(expected, generation, currentTarget)) return@launch
                applyUnit(result, clearDraft = false)
            } finally {
                finish(expected)
            }
        }
    }
    private fun applyUnit(result: ClientResult<Unit>, clearDraft: Boolean) {
        when (result) {
            is ClientResult.Ready -> {
                local.update {
                    it.copy(
                        draft = if (clearDraft) "" else it.draft,
                        composer = ComposerMode.SEND,
                        actionTarget = null,
                        expectedRevision = 0,
                        selectedId = null,
                        deliveryNotice = null
                    )
                }
                needsRefresh = true
            }
            is ClientResult.Unavailable -> local.update {
                it.copy(unavailable = uiText(R.string.ui_sending_unavailable_draft_kept))
            }
            is ClientResult.Failed -> local.update {
                it.copy(
                    problem = actionFailure(result.problem),
                    deliveryNotice = failedNotice(result.problem)
                )
            }
        }
    }
    private fun finish(expected: Long) {
        if (expected != ticket) return
        local.update { it.copy(loading = false, sending = false) }
        if (needsRefresh) {
            val forceHeader = needsHeaderRefresh
            needsRefresh = false
            needsHeaderRefresh = false
            read(forceHeaderRefresh = forceHeader)
        }
    }

    /** One shared subscription for the identity topics, tied to the message watch of the same target. */
    private var identityWatch: Job? = null
    private var identityTarget: Pair<Target, String>? = null

    /** Starts the identity subscription of a direct chat and reads its identity and security once the peer is known. */
    private fun watchIdentity(current: Target, root: String) {
        if (identityTarget == current to root && identityWatch?.isActive == true) return
        identityWatch?.cancel()
        identityTarget = current to root
        val generation = session.status.value.generation
        readIdentity(current, root, afterAccept = false)
        readSecurity(current)
        identityWatch = viewModelScope.launch {
            identity.changes(current.account).collect { signal ->
                if (target != current || session.status.value.generation != generation) return@collect
                when (signal) {
                    is IdentitySignal.Changed -> if (signal.change.contact == root) applyChange(current, signal.change)
                    // Silent: no timeline line, only a fresh read of the encryption state.
                    is IdentitySignal.DevicesChanged ->
                        if (signal.conversation == null || signal.conversation == current.conversation) readSecurity(current)
                    IdentitySignal.Resync -> {
                        readIdentity(current, root, afterAccept = false)
                        readSecurity(current)
                    }
                }
            }
        }
    }

    /**
     * Reads the peer's status. A status that reports no state does not clear a change an event delivered; only an accept
     * outcome ([afterAccept]) lets an unknown state replace it.
     */
    private fun readIdentity(current: Target, root: String, afterAccept: Boolean, then: ((IdentityState?) -> Unit)? = null) {
        val generation = session.status.value.generation
        viewModelScope.launch {
            val result = identity.identity(current.account, root)
            if (target != current || session.status.value.generation != generation) return@launch
            val read = (result as? ClientResult.Ready)?.value
            if (read == null) {
                // No identity feature at all is not a change; a failed read is unknown, and a held send stays held.
                then?.invoke(if (result is ClientResult.Unavailable) IdentityState.UNKNOWN else null)
                return@launch
            }
            val (readState, change) = read
            val next = if (readState == IdentityState.UNKNOWN && !afterAccept && local.value.identityState == IdentityState.CHANGED) {
                IdentityState.CHANGED
            } else {
                readState
            }
            if (change != null) pendingChange = change else if (next != IdentityState.CHANGED) pendingChange = null
            local.update { it.copy(identityState = next, sendBlocked = it.sendBlocked && next == IdentityState.CHANGED) }
            pendingChange?.let(review::update)
            then?.invoke(next)
        }
    }

    private fun readSecurity(current: Target) {
        val generation = session.status.value.generation
        viewModelScope.launch {
            val result = identity.security(current.account, current.conversation)
            if (target != current || session.status.value.generation != generation) return@launch
            val security = (result as? ClientResult.Ready)?.value ?: return@launch
            // One line per recovery, whatever number of reads report it.
            if (security.warning == SecurityWarning.FORK_RECOVERED && lineKeys.add("fork:" + security.epoch)) {
                addServiceLine(uiText(R.string.security_warning_fork_recovered))
            }
        }
    }

    /** A `contact.identity_changed` event: the banner, the sheet and a timeline line; nothing is accepted. */
    private fun applyChange(current: Target, change: IdentityChange) {
        pendingChange = change
        review.update(change)
        local.update { it.copy(identityState = IdentityState.CHANGED) }
        if (lineKeys.add("changed:" + change.newAnchor.hashCode())) {
            addServiceLine(uiText(R.string.identity_timeline_changed, UiText.Untrusted(local.value.peerName.orEmpty())))
        } else {
            publish()
        }
    }

    private fun addServiceLine(text: UiText) {
        val nowMs = System.currentTimeMillis()
        val at = nowMs / 1000L
        val item = MessageItem(IDENTITY_LINE + serviceLines.size + ":" + at, "", false, false, text, at, service = true)
        serviceLines += LocalServiceLine(item, nowMs, window.lastOrNull()?.id)
        publish()
    }

    /** `identity_change_pending`: the composer prompt, and a status read for the anchor the sheet needs. */
    private fun blockedByIdentity(current: Target, block: SendBlock) {
        if (block !is SendBlock.IdentityChangePending) return
        local.update { it.copy(identityState = IdentityState.CHANGED, sendBlocked = true) }
        peerRoot?.let { readIdentity(current, it, afterAccept = false) }
    }

    private fun openReview() {
        val current = target ?: return
        val root = peerRoot ?: return
        if (local.value.identityState != IdentityState.CHANGED) return
        val change = pendingChange
        review.open(current.account, root, change, change?.username, change?.aiFlag ?: local.value.titleAi)
    }

    /** After an accept attempt the status is read again; an accepted change also gets its timeline line. */
    private fun reviewOutcome(account: String, contact: String, outcome: AcceptOutcome, anchor: String) {
        val current = target ?: return
        if (current.account != account || peerRoot != contact) return
        when (outcome) {
            AcceptOutcome.Accepted -> {
                // The banner clears only if the pending change is still the one that was accepted.
                if (pendingChange != null && pendingChange?.newAnchor != anchor) {
                    readIdentity(current, contact, afterAccept = false)
                    return
                }
                pendingChange = null
                local.update { it.copy(identityState = IdentityState.UNKNOWN, sendBlocked = false) }
                addServiceLine(uiText(R.string.identity_timeline_accepted, UiText.Untrusted(local.value.peerName.orEmpty())))
                readIdentity(current, contact, afterAccept = true)
            }
            AcceptOutcome.AlreadyHandled -> {
                // Same rule as an accept: only the handled anchor clears; a newer pending change stays and is read again.
                if (pendingChange != null && pendingChange?.newAnchor != anchor) {
                    readIdentity(current, contact, afterAccept = false)
                    return
                }
                pendingChange = null
                local.update { it.copy(identityState = IdentityState.UNKNOWN, sendBlocked = false) }
                readIdentity(current, contact, afterAccept = true)
            }
            AcceptOutcome.ChangedAgain -> readIdentity(current, contact, afterAccept = false)
            is AcceptOutcome.Failed -> Unit
        }
    }

    private fun ensureWatch(current: Target) {
        if (watchTarget == current && watch?.isActive == true) return
        watch?.cancel()
        watchTarget = current
        watch = viewModelScope.launch {
            var backoffMs = WATCH_RETRY_INITIAL_MS
            while (currentCoroutineContext().isActive && target == current) {
                var immediate = false
                var delivered = false
                try {
                    history.updates(current.account).collect { result ->
                        if (target != current || session.status.value.phase != ClientPhase.OPEN) return@collect
                        if (result is ClientResult.Ready) {
                            delivered = true
                            backoffMs = WATCH_RETRY_INITIAL_MS
                            result.value.peerTyping?.let { typing -> applyPeerTyping(current, typing) }
                            result.value.agentProgress?.let { progress -> applyAgentProgress(current, progress) }
                            result.value.erase?.let { step -> applyErase(current, step) }
                            result.value.sendChanged?.let { changed -> applySendChanged(current, changed) }
                            result.value.voiceTranscript?.let { transcript -> applyVoiceTranscriptSignal(current, transcript) }
                            val matchesConversation = result.value.conversationId == null ||
                                result.value.conversationId == current.conversation
                            if (result.value.refresh && matchesConversation) {
                                val forceHeader = result.value.conversationId == null
                                if (request?.isActive == true) {
                                    needsRefresh = true
                                    if (forceHeader) needsHeaderRefresh = true
                                } else {
                                    read(forceHeaderRefresh = forceHeader)
                                }
                            }
                            if (result.value.resubscribe) immediate = true
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // Retry with capped backoff instead of letting the event watcher die permanently.
                }
                if (!currentCoroutineContext().isActive || target != current) break
                if (session.status.value.phase != ClientPhase.OPEN) break
                if (immediate) {
                    backoffMs = WATCH_RETRY_INITIAL_MS
                    continue
                }
                if (delivered) backoffMs = WATCH_RETRY_INITIAL_MS
                delay(backoffMs)
                backoffMs = (backoffMs * 2L).coerceAtMost(WATCH_RETRY_MAX_MS)
            }
        }
    }

    /**
     * Handles an async `conversation.send.changed` update for the open conversation, correlating by `operationId`
     * (or `clientMessageId`) and supporting both event-before-response and event-after-response ordering.
     */
    private fun applySendChanged(current: Target, update: SendChangedSignal) {
        if (update.conversationId != current.conversation) return
        val matched = outbox.entries.firstOrNull { (_, row) ->
            row.operation == update.operationId ||
                (update.clientMessageId != null && row.clientMessageId == update.clientMessageId)
        }
        val id = matched?.key
        val outgoing = matched?.value
        if (update.deliveryState == SendDeliveryState.SUBMITTED || update.deliveryState == SendDeliveryState.FAILED) {
            settledSendEvents.remove(update.operationId)
            settledSendEvents[update.operationId] = update
            while (settledSendEvents.size > SETTLED_SEND_LIMIT) {
                settledSendEvents.remove(settledSendEvents.keys.first())
            }
        }
        update.messageId?.let { messageId ->
            queue.learnDelivered(current.account, update.operationId, messageId)
        }
        if (id == null || outgoing == null) {
            if (update.deliveryState == SendDeliveryState.SUBMITTED || update.deliveryState == SendDeliveryState.LOCAL) {
                val settledId = update.messageId
                viewModelScope.launch(NonCancellable) {
                    if (!update.partial && !settledId.isNullOrEmpty()) {
                        val storedRow = outboxStore.load(current.account, current.conversation)
                            .firstOrNull { it.operation == update.operationId }
                        if (storedRow != null && storedRow.media.isNotEmpty()) {
                            val stagedItems = withContext(Dispatchers.IO) { storedRow.media.toPresentStagedMedia() }
                            if (stagedItems.isNotEmpty()) {
                                media.persistOutbound(current.account, current.conversation, settledId, stagedItems)
                            }
                            withContext(Dispatchers.IO) { storedRow.media.forEach { File(it.path).delete() } }
                        }
                    }
                    outboxStore.completePending(current.account, current.conversation, update.operationId)
                }
                if (request?.isActive == true) needsRefresh = true else read()
            }
            return
        }
        if (outgoing.deleting || outgoing.cancelled) return
        update.clientMessageId?.let { outgoing.clientMessageId = it }
        update.messageId?.let { outgoing.messageId = it }
        when (update.deliveryState) {
            SendDeliveryState.PENDING -> {
                if (!outgoing.asyncSettled && outgoing.delivery != LocalDelivery.SENDING) {
                    outgoing.delivery = LocalDelivery.SENDING
                    publish()
                }
            }
            SendDeliveryState.SUBMITTED, SendDeliveryState.LOCAL -> {
                val messageId = update.messageId
                if (!update.partial && !messageId.isNullOrEmpty()) {
                    val stagedSnapshot = outgoing.staged.toList()
                    outgoing.asyncSettled = true
                    outgoing.delivered = true
                    outgoing.deliveredAtTicket = ticket
                    outgoing.messageId = messageId
                    cancelOnlineRetry(id)
                    if (stagedSnapshot.isNotEmpty()) {
                        recentlySent[id] = outgoing
                    }
                    reconcileTextOutbox()
                    viewModelScope.launch(NonCancellable) {
                        if (stagedSnapshot.isNotEmpty()) {
                            media.persistOutbound(current.account, current.conversation, messageId, stagedSnapshot)
                        }
                        outboxStore.completePending(current.account, current.conversation, outgoing.operation)
                    }
                    local.update { it.copy(deliveryNotice = null) }
                    publish()
                    viewModelScope.launch { channel.send(ChatEvent.Sent) }
                    if (request?.isActive == true) needsRefresh = true else read()
                } else {
                    outgoing.asyncSettled = true
                    cancelOnlineRetry(id)
                    outgoing.delivery = LocalDelivery.FAILED
                    outgoing.definite = false
                    outgoing.uncertain = true
                    val problem = ClientProblem(ClientFailureKind.FAILED, 16, ClientOutcome.UNKNOWN)
                    local.update { it.copy(problem = sendFailure(problem), deliveryNotice = null) }
                    publish()
                    if (request?.isActive == true) needsRefresh = true else read()
                }
            }
            SendDeliveryState.FAILED -> {
                outgoing.asyncSettled = true
                cancelOnlineRetry(id)
                val problem = update.failureProblem()
                val code = MediaRefusals.code(problem)
                val block = SendBlock.of(problem, peerRoot)
                val staged = outgoing.staged
                val isTextOnly = staged.isEmpty() && outgoing.media.isEmpty()
                outgoing.delivery = LocalDelivery.FAILED
                outgoing.reason = code
                outgoing.definite = when {
                    update.retryableSameKey -> false
                    isTextOnly -> true
                    else -> SendRefusals.isDefinite(code)
                }
                if (staged.isNotEmpty() && !outgoing.definite) outgoing.uncertain = true
                outgoing.blocked = block != null
                if (block != null) {
                    queue.hold(current.account, outgoing.prepares, true)
                    viewModelScope.launch(NonCancellable) {
                        outboxStore.blockPending(current.account, current.conversation, outgoing.operation)
                    }
                    blockedByIdentity(current, block)
                }
                local.update {
                    it.copy(
                        problem = when {
                            block != null -> null
                            staged.isNotEmpty() && code == "cancelled" -> null
                            staged.isNotEmpty() -> mediaFailure(problem, mediaLimits.maxDevices, local.value.title)
                                ?: sendFailure(problem)
                            else -> sendFailure(problem)
                        },
                        deliveryNotice = if (block != null || staged.isNotEmpty()) null else failedNotice(problem)
                    )
                }
                publish()
            }
        }
    }

    /**
     * One PRX history erase step of the open conversation: in progress until every target PRX named completed (then the
     * local notification), and a final failure offers erasing again when this chat started the erase.
     */
    private fun applyErase(current: Target, step: HistoryEraseStep) {
        if (step.conversationId != current.conversation) return
        val before = eraseSteps.values.toList()
        eraseSteps[step.agentId] = step.state
        val states = eraseSteps.values
        val notice = when {
            HistoryEraseState.FAILED_FINAL in states ->
                EraseNotice(uiText(R.string.chat_erase_failed), failed = true, retry = lastErased?.first == current)
            states.all { it == HistoryEraseState.COMPLETED } -> EraseNotice(uiText(R.string.chat_erase_done))
            else -> EraseNotice(uiText(R.string.chat_erase_progress))
        }
        local.update { it.copy(erase = notice) }
        val done = states.all { it == HistoryEraseState.COMPLETED }
        if (done && !(before.isNotEmpty() && before.all { it == HistoryEraseState.COMPLETED })) {
            viewModelScope.launch { channel.send(ChatEvent.HistoryErased) }
        }
    }

    private fun retryErase() {
        val current = target ?: return
        val (erasedIn, message) = lastErased ?: return
        if (erasedIn != current) return
        eraseSteps.clear()
        local.update { it.copy(erase = EraseNotice(uiText(R.string.chat_erase_progress))) }
        deleteForEveryone(message)
    }

    private fun applyPeerTyping(current: Target, typing: PeerTyping) {
        if (typing.conversationId != current.conversation) return
        val now = clockMs()
        val visible = typing.active && now < typing.expiresAtMs
        local.update { it.copy(peerTyping = visible) }
        typingExpiry?.cancel()
        if (!visible) {
            typingExpiry = null
            return
        }
        val wait = typing.expiresAtMs - now
        typingExpiry = viewModelScope.launch {
            delay(wait)
            if (target == current) local.update { it.copy(peerTyping = false) }
        }
    }

    private fun applyAgentProgress(current: Target, progress: AgentProgressSignal) {
        if (progress.conversationId != current.conversation) return
        when {
            progress.isTerminal -> {
                activeAgentTurnId = null
                clearPeerTypingClock()
                if (local.value.peerTyping) local.update { it.copy(peerTyping = false) }
            }
            progress.isActive -> {
                progress.turnId?.let { activeAgentTurnId = it }
                local.update { it.copy(peerTyping = true) }
                typingExpiry?.cancel()
                typingExpiry = viewModelScope.launch {
                    delay(AGENT_PROGRESS_TTL_MS)
                    if (target == current) {
                        activeAgentTurnId = null
                        local.update { it.copy(peerTyping = false) }
                    }
                }
            }
        }
    }

    private fun clearPeerTypingClock() {
        typingExpiry?.cancel()
        typingExpiry = null
    }

    private fun syncTyping(active: Boolean) {
        val current = target ?: return
        // Typing indicators are best-effort ephemeral signals. Group typing and Notepad omit typing signals.
        if (current.group != null || typingRefused || local.value.isNotepad || NotepadSpec.isNotepadId(current.conversation)) return
        if (active) {
            if (typingCooldown?.isActive == true) return
            typingActive = true
            typingCooldown = viewModelScope.launch { delay(TYPING_REFRESH_MS) }
        } else {
            typingCooldown?.cancel()
            typingCooldown = null
            if (!typingActive) return
            typingActive = false
        }
        typingJob?.cancel()
        typingJob = viewModelScope.launch {
            val result = history.setTyping(current.account, current.conversation, active)
            if (target != current || session.status.value.phase != ClientPhase.OPEN) return@launch
            val groupRefused = result is ClientResult.Failed &&
                (result.problem.check == UNSUPPORTED_FOR_GROUP || result.problem.statusName == UNSUPPORTED_FOR_GROUP)
            val permanentRefusal = result is ClientResult.Unavailable || groupRefused
            if (permanentRefusal) {
                typingRefused = true
                typingActive = false
                typingCooldown?.cancel()
                typingCooldown = null
            } else if (result !is ClientResult.Ready && active) {
                // Transient refusal (e.g. peer offline, ephemeral host reconnecting, cadence, or authorization):
                // stay silent, skip a follow-up stop for an undelivered start, and let the cooldown prevent spam.
                typingActive = false
            }
        }
    }
    private fun stopTyping() {
        val current = target
        val wasActive = typingActive
        typingActive = false
        typingCooldown?.cancel()
        typingCooldown = null
        typingJob?.cancel()
        typingJob = null
        if (
            wasActive &&
            current != null &&
            current.group == null &&
            !typingRefused &&
            !local.value.isNotepad &&
            !NotepadSpec.isNotepadId(current.conversation)
        ) {
            val account = current.account
            val conversation = current.conversation
            viewModelScope.launch { history.setTyping(account, conversation, false) }
        }
    }
    private fun itemOf(row: TimelineSummary): TimelineItem = when (row) {
        is CallSummary -> CallItem(row.id, row.createdAt, row.own)
        is MessageSummary -> messageItem(row)
    }

    private fun messageItem(row: MessageSummary): MessageItem {
        // A service row, and a row this client cannot display, are centred lines (never an own bubble). The device id
        // of the sender is never a name: a peer without a resolved name is shown as a neutral member.
        val centred = row.service || (row.placeholder && !row.deleted)
        val content = when {
            row.deleted -> uiText(if (row.own) R.string.ui_message_deleted_own else R.string.ui_message_deleted)
            row.service && row.text == null -> uiText(serviceLine(row.serviceAction))
            row.placeholder -> uiText(R.string.ui_message_placeholder)
            row.text == null && row.attachments.isNotEmpty() -> UiText.Data("")
            else -> row.text?.let { UiText.Data(it) } ?: uiText(R.string.ui_message_content_is_unavailable)
        }
        val hydratedTranscript = if (row.deleted) {
            null
        } else {
            row.voiceTranscript ?: row.attachments.firstNotNullOfOrNull { if (it.voiceNote) it.voiceTranscript else null }
        }
        val transcriptState = if (row.deleted) {
            scrubLocalVoiceTranscript(row.id)
            VoiceTranscriptUiState.Idle
        } else {
            val activeJob = transcribeJobs[row.id]?.isActive == true
            val hydratedUi = hydratedTranscript?.toUiState()
            val override = if (
                !activeJob &&
                hydratedUi is VoiceTranscriptUiState.Ready &&
                voiceTranscriptStates[row.id] is VoiceTranscriptUiState.Loading
            ) {
                voiceTranscriptStates.remove(row.id)
                null
            } else {
                voiceTranscriptStates[row.id]
            }
            when {
                override is VoiceTranscriptUiState.Loading && activeJob -> override
                hydratedUi is VoiceTranscriptUiState.Ready -> hydratedUi
                override != null -> override
                hydratedUi != null -> hydratedUi
                else -> VoiceTranscriptUiState.Idle
            }
        }
        return MessageItem(
            row.id,
            if (row.deleted) "" else row.senderName.orEmpty(),
            row.own && !centred,
            row.deleted,
            content,
            row.createdAt,
            row.revision,
            row.edited,
            row.replyPreview?.let { UiText.Data(it) },
            row.placeholder,
            centred,
            receiptLabel(row.receipts),
            reconcileDmReactions(
                row.id,
                row.reactions.map { ReactionCount(it.token, it.count, it.mine, it.actors.toPersistentList()) }
            ).toPersistentList(),
            attachments = if (row.deleted) persistentListOf() else row.attachments.map { attachmentItem(it, row.own) }.toPersistentList(),
            senderAi = row.senderAi,
            sourceLabel = if (row.deleted) null else row.sourceLabel,
            voiceTranscript = transcriptState,
            voiceTranscriptCollapsed = !row.deleted && row.id in collapsedTranscriptIds
        )
    }

    private fun reconcileDmReactions(messageId: String, authoritative: List<ReactionCount>): List<ReactionCount> {
        if (pendingDmReactions.isEmpty()) return authoritative
        val now = clockMs()
        pendingDmReactions.entries.removeAll { it.value.expiresAtMs <= now }
        val matching = pendingDmReactions.entries
            .filter { it.value.messageId == messageId }
            .map { it.key to it.value }
        if (matching.isEmpty()) return authoritative
        val merged = authoritative.toMutableList()
        for ((key, pending) in matching) {
            val idx = merged.indexOfFirst { it.token == pending.token }
            if (pending.remove) {
                if (idx >= 0) {
                    val cur = merged[idx]
                    val caughtUp = !cur.mine && (!pending.baselineMine || cur.count < pending.baselineCount)
                    if (caughtUp) {
                        pendingDmReactions.remove(key)
                    } else {
                        val nextCount = if (cur.mine || cur.count >= pending.baselineCount) {
                            (cur.count - 1).coerceAtLeast(0)
                        } else {
                            cur.count
                        }
                        if (nextCount == 0) {
                            merged.removeAt(idx)
                        } else {
                            merged[idx] = cur.copy(count = nextCount, mine = false)
                        }
                    }
                } else {
                    pendingDmReactions.remove(key)
                }
            } else if (idx >= 0) {
                val cur = merged[idx]
                if (cur.mine) {
                    pendingDmReactions.remove(key)
                } else {
                    val nextCount = if (pending.baselineMine) cur.count else maxOf(cur.count, pending.baselineCount + 1)
                    merged[idx] = cur.copy(count = nextCount, mine = true)
                }
            } else {
                merged += ReactionCount(pending.token, maxOf(1, pending.baselineCount + 1), mine = true)
            }
        }
        return merged
    }

    /** Records the attachment references of new rows, purges erased ones and looks up held files. */
    private fun remember(rows: List<TimelineSummary>) {
        val currentTarget = target ?: return
        val fresh = ArrayList<MediaAttachment>()
        rows.forEach { row ->
            row.hlcMs?.let { windowHlcMs[row.id] = it }
            val message = row as? MessageSummary ?: return@forEach
            if (message.deleted) {
                if (references.values.any { it.messageId == message.id }) {
                    references.keys.removeAll { it.startsWith(message.id + "/") }
                    referenceOwn.keys.removeAll { it.startsWith(message.id + "/") }
                    autoVoicePrecacheAttempted.removeAll { it.startsWith(message.id + "/") }
                    viewModelScope.launch { media.purge(currentTarget.account, message.id) }
                }
                return@forEach
            }
            message.attachments.forEach { attachment ->
                val key = keyOf(attachment)
                referenceOwn[key] = message.own
                if (references.put(key, attachment) == null) fresh += attachment
            }
        }
        if (fresh.isEmpty()) return
        viewModelScope.launch {
            val files = media.locate(currentTarget.account, fresh)
            if (target != currentTarget) return@launch
            var changed = false
            fresh.forEachIndexed { index, attachment ->
                files.getOrNull(index)?.let {
                    located[keyOf(attachment)] = it.path
                    changed = true
                }
            }
            if (changed) refreshAttachments(fresh.mapTo(HashSet()) { it.messageId })
            autoPrecacheVoiceNotes(currentTarget, fresh)
        }
    }

    /**
     * Automatically triggers background private-cache downloads for non-deleted, non-expired voice notes (`<= 16 MiB`)
     * that do not yet have a verified local copy, deduplicated per session key without marking `voicePlayed`.
     */
    private fun autoPrecacheVoiceNotes(currentTarget: Target, candidates: Collection<MediaAttachment>) {
        if (!workable()) return
        val nowSec = clockMs() / 1000L
        val trustedThread = local.value.isNotepad ||
            NotepadSpec.isNotepadId(currentTarget.conversation) ||
            local.value.titleAi ||
            !peerUntrusted
        for (attachment in candidates) {
            if (!attachment.voiceNote) continue
            if (attachment.size !in 0L..VoiceCacheIntegrity.MAX_AUTO_PRECACHE_BYTES) continue
            val key = keyOf(attachment)
            if (key in located) continue
            val own = referenceOwn[key] == true
            if (!own && !trustedThread) continue
            if (!own && attachment.availableUntil?.let { nowSec > it } == true) continue
            val existingTransfer = transfers[key]
            if (existingTransfer == TransferState.Expired ||
                existingTransfer == TransferState.Revoked ||
                existingTransfer == TransferState.NotGrantee ||
                existingTransfer == TransferState.BlockedByPolicy
            ) {
                continue
            }
            if (!autoVoicePrecacheAttempted.add(key)) continue
            download(currentTarget, attachment)
        }
    }

    private fun rearmVoiceAutoPrecache(currentTarget: Target) {
        val retryableKeys = autoVoicePrecacheAttempted.filter { key ->
            key !in located && (transfers[key] == null || (transfers[key] as? TransferState.Failed)?.retryable == true)
        }
        if (retryableKeys.isNotEmpty()) {
            autoVoicePrecacheAttempted.removeAll(retryableKeys.toSet())
        }
        autoPrecacheVoiceNotes(currentTarget, references.values.toList())
    }

    private fun attachmentItem(attachment: MediaAttachment, own: Boolean): AttachmentItem {
        val key = keyOf(attachment)
        val path = located[key]
        val transfer = transfers[key]
        val status = when (transfer) {
            null, TransferState.Cancelled, TransferState.Idle -> when {
                path != null -> AttachmentStatus.READY
                !own && attachment.availableUntil?.let { clockMs() / 1000 > it } == true -> AttachmentStatus.EXPIRED
                else -> AttachmentStatus.AVAILABLE
            }
            is TransferState.Ready -> AttachmentStatus.READY
            TransferState.Queued -> AttachmentStatus.WAITING
            is TransferState.Downloading, is TransferState.Playable, is TransferState.Preparing, is TransferState.Uploading ->
                AttachmentStatus.LOADING
            is TransferState.Paused -> AttachmentStatus.PAUSED
            TransferState.Expired -> AttachmentStatus.EXPIRED
            TransferState.Revoked -> AttachmentStatus.REVOKED
            TransferState.NotGrantee -> AttachmentStatus.NOT_ON_DEVICE
            TransferState.BlockedByPolicy -> AttachmentStatus.HIDDEN
            is TransferState.Failed -> AttachmentStatus.FAILED
        }
        val note = (transfer as? TransferState.Failed)?.let { failed ->
            if (attachment.voiceNote && (!network.isOnline() || isOfflineVoiceErrorCode(failed.reason))) {
                uiText(R.string.chat_voice_offline_uncached)
            } else {
                failed.reason?.let(::downloadFailure)
            }
        }
        return AttachmentItem(
            attachment.messageId,
            attachment.index,
            if (attachment.voiceNote) AttachmentKind.FILE else kindOf(attachment.declaredMime, attachment.fileName),
            attachment.fileName,
            attachment.size,
            attachment.aspectRatio,
            status,
            path,
            attachment.declaredMime,
            progress = transfer.fraction,
            durationMs = attachment.durationMs,
            note = note,
            playable = transfer is TransferState.Playable,
            width = attachment.width,
            height = attachment.height,
            animatedFlag = attachment.animated,
            thumbnail = attachment.thumbnail,
            voiceNote = attachment.voiceNote,
            voicePlayed = own || attachment.voicePlayed,
            waveform = attachment.waveform.orEmpty().toPersistentList()
        )
    }

    /** Re-maps only the rows whose attachments changed. */
    private fun refreshAttachments(messages: Set<String>) {
        for (index in window.indices) {
            val row = window[index] as? MessageItem ?: continue
            if (row.id !in messages) continue
            val items = references.values.filter { it.messageId == row.id }.sortedBy { it.index }
            window[index] = row.copy(attachments = items.map { attachmentItem(it, row.own) }.toPersistentList())
        }
        refreshGallery(messages)
        val viewer = local.value.viewer
        if (viewer != null) {
            val key = viewer.key
            refOf(key)?.let { reference ->
                val item = attachmentItem(reference, false)
                local.update {
                    when {
                        // The finished file replaces the stream (the import handle ends with the download).
                        item.status == AttachmentStatus.READY -> it.copy(viewer = item, viewerStream = null)
                        // Playing while downloading: the viewer stays open until the person closes it.
                        it.viewerStream != null && item.status in STREAMING -> it.copy(viewer = item)
                        else -> it.copy(viewer = null, viewerStream = null)
                    }
                }
            }
        }
        val pendingKey = pendingViewerKey
        if (pendingKey != null && local.value.viewer == null) {
            val reference = refOf(pendingKey)
            if (reference != null) {
                val item = attachmentItem(reference, false)
                when {
                    item.status == AttachmentStatus.READY && item.localPath != null && item.kind != AttachmentKind.FILE -> {
                        pendingViewerKey = null
                        local.update { it.copy(viewer = item, viewerPosition = viewerPosition(item), viewerStream = null) }
                    }
                    item.status in TERMINAL_PENDING_VIEWER_STATUS -> pendingViewerKey = null
                }
            }
        }
        publish()
    }

    private fun refOf(key: String): MediaAttachment? = references[key] ?: galleryRefs[key]

    private fun outboxAttachment(key: String): AttachmentItem? {
        val messageId = key.substringBeforeLast('/', "")
        val index = key.substringAfterLast('/', "").toIntOrNull() ?: return null
        val outgoing = outbox[messageId]
            ?: outbox.values.firstOrNull { it.delivered && it.messageId == messageId }
            ?: return null
        val staged = outgoing.staged.getOrNull(index) ?: return null
        if (!staged.file.isFile) return null
        return AttachmentItem(
            messageId = messageId,
            index = index,
            kind = if (staged.voiceNote) AttachmentKind.FILE else kindOf(staged.mime, staged.fileName),
            fileName = staged.fileName,
            size = staged.size,
            aspect = stagedAspect(staged),
            status = AttachmentStatus.READY,
            localPath = staged.file.path,
            mime = staged.mime,
            durationMs = staged.durationMs,
            width = staged.width,
            height = staged.height,
            animatedFlag = staged.animated,
            thumbnail = staged.thumbnail,
            voiceNote = staged.voiceNote,
            voicePlayed = true,
            waveform = staged.waveform.orEmpty().toPersistentList()
        )
    }

    private fun openAttachment(key: String) {
        val currentTarget = target ?: return
        val attachment = refOf(key)
        if (attachment == null) {
            val localItem = outboxAttachment(key) ?: return
            if (localItem.voiceNote) return
            val path = localItem.localPath ?: return
            pendingViewerKey = null
            if (localItem.kind != AttachmentKind.FILE) {
                local.update { it.copy(viewer = localItem, viewerPosition = null, viewerStream = null) }
            } else {
                viewModelScope.launch { channel.send(ChatEvent.File(path, localItem.mime, localItem.fileName, FileUse.OPEN)) }
            }
            return
        }
        val item = attachmentItem(attachment, false)
        if (item.voiceNote) {
            fetchVoiceNote(key)
            return
        }
        when (item.status) {
            AttachmentStatus.READY -> {
                pendingViewerKey = null
                val path = item.localPath ?: return
                if (item.kind != AttachmentKind.FILE) {
                    local.update { it.copy(viewer = item, viewerPosition = viewerPosition(item)) }
                } else {
                    viewModelScope.launch { channel.send(ChatEvent.File(path, item.mime, item.fileName, FileUse.OPEN)) }
                }
            }
            AttachmentStatus.AVAILABLE, AttachmentStatus.FAILED, AttachmentStatus.HIDDEN -> {
                if (item.kind != AttachmentKind.FILE) pendingViewerKey = key
                download(currentTarget, attachment)
            }
            // A video plays while it downloads: the viewer reads the verified part through the SDK.
            AttachmentStatus.LOADING -> if (item.playable) {
                val reader = media.reader(currentTarget.account, attachment)
                if (reader != null) {
                    pendingViewerKey = null
                    local.update { it.copy(viewer = item, viewerPosition = null, viewerStream = reader) }
                } else if (item.kind != AttachmentKind.FILE) {
                    pendingViewerKey = key
                }
            } else if (item.kind != AttachmentKind.FILE) {
                pendingViewerKey = key
            }
            AttachmentStatus.PAUSED -> {
                if (item.kind != AttachmentKind.FILE) pendingViewerKey = key
                resumeTransfer(key)
            }
            else -> Unit
        }
    }

    /** Pause of one attachment's transfer; a local send pauses as a whole (its prepares share one upload). */
    private fun pauseTransfer(key: String) {
        val currentTarget = target ?: return
        outbox[key.substringBeforeLast('/')]?.let { outgoing ->
            if (outgoing.delivery != LocalDelivery.SENDING && outgoing.delivery != LocalDelivery.QUEUED) return
            outgoing.paused = true
            // The person's pause is theirs: no automatic resume overrides it.
            queue.hold(currentTarget.account, outgoing.prepares, true)
            publish()
            viewModelScope.launch { queue.pauseUpload(currentTarget.account, outgoing.operation) }
            return
        }
        refOf(key)?.let { queue.pause(currentTarget.account, it) }
    }

    /**
     * Resume always reaches the SDK: a send paused by the person or by the SDK on its own (a lock drained it) continues
     * if it still runs here, else it is sent again under the same operation id and the SDK resumes from its slices.
     */
    private fun resumeTransfer(key: String) {
        val currentTarget = target ?: return
        val id = key.substringBeforeLast('/')
        outbox[id]?.let { outgoing ->
            // A send blocked by a review goes again only by the resend that checks the review first.
            if (outgoing.blocked) {
                retry(id)
                return
            }
            val live = queue.current.value[MediaTransfers.uploadKey(currentTarget.account, outgoing.operation)]
            if (!outgoing.paused && live !is TransferState.Paused) return
            outgoing.paused = false
            queue.hold(currentTarget.account, outgoing.prepares, false)
            publish()
            if (!workable()) return
            viewModelScope.launch {
                if (!queue.resumeUpload(currentTarget.account, outgoing.operation) && target == currentTarget) {
                    if (outgoing.delivery != LocalDelivery.SENDING) {
                        outgoing.delivery = LocalDelivery.SENDING
                        publish()
                        deliver(currentTarget, id)
                    }
                }
            }
            return
        }
        refOf(key)?.let {
            watchTransfers(currentTarget)
            queue.resume(currentTarget.account, it)
        }
    }

    /**
     * Cancel: a download goes back to "not downloaded"; a send whose request has not left becomes "cancelled"; any other
     * send is a delete for everyone, after confirmation.
     */
    private fun cancelTransfer(key: String) {
        val currentTarget = target ?: return
        val id = key.substringBeforeLast('/')
        outbox[id]?.let { outgoing ->
            when {
                // Its request may have left: only a delete for everyone ends it, after the person confirms.
                outgoing.issued -> local.update { it.copy(cancelSend = id) }
                outgoing.cancelled || outgoing.deleting -> Unit
                // Not issued: the local cancel. If the commit point stores its prepares first, it asks for the delete.
                outgoing.delivery == LocalDelivery.SENDING || outgoing.delivery == LocalDelivery.QUEUED || outgoing.paused ->
                    cancelLocally(id, outgoing)
                else -> Unit
            }
            return
        }
        if (pendingViewerKey == key) pendingViewerKey = null
        refOf(key)?.let { queue.cancel(currentTarget.account, it) }
    }

    /**
     * The person confirmed "Delete for everyone" for a send whose request may have left. The delete is recorded sealed
     * in the application queue first; only then does the row leave this chat's outbox and are its staged files erased.
     * The queue runs it to its end, whichever chat is open, and after a lock or restart.
     */
    private fun confirmCancelSend() {
        val currentTarget = target ?: return
        val id = local.value.cancelSend ?: return
        local.update { it.copy(cancelSend = null) }
        val outgoing = outbox[id] ?: recentlySent.remove(id) ?: return
        if (outgoing.deleting) return
        outgoing.deleting = true
        val job = jobOf(
            currentTarget,
            id,
            outgoing.operation,
            outgoing.text,
            outgoing.sentAt,
            outgoing.prepares,
            outgoing.body,
            outgoing.queuedMedia()
        )
            .copy(messageId = outgoing.messageId)
        viewModelScope.launch {
            // Holding the send's lock, the delete re-reads the stored entry: a key the new-key decision minted meanwhile
            // is the one it deletes (K0-3).
            val recorded = queue.startDelete(job) { asked ->
                outboxStore.load(currentTarget.account, currentTarget.conversation)
                    .singleOrNull { it.id == id && it.operation != asked.operation }
                    ?.let { asked.copy(operation = it.operation, prepares = it.prepares, body = it.body) }
            }
            if (target != currentTarget) return@launch
            if (!recorded) {
                outgoing.deleting = false
                local.update { it.copy(problem = uiText(R.string.chat_delete_everyone_failed)) }
                publish()
                return@launch
            }
            outbox.remove(id)
            publish()
            // The journal owns it now; the stored entry goes (a restore skips it anyway). Its staged files stay for the
            // row's picture until the delete ends or the person removes it.
            outboxStore.update(currentTarget.account, currentTarget.conversation) { list -> list.filterNot { it.id == id } }
        }
    }

    /** Remove from this phone, after the confirmation: the undecided delete is given up here only. */
    private fun confirmRemove() {
        val currentTarget = target ?: return
        val id = local.value.removeSend ?: return
        local.update { it.copy(removeSend = null) }
        outbox[id]?.takeIf { it.stopped }?.let { stopped ->
            // Its prepares were already cancelled when it was stopped: removed here only, with its staged files, holding
            // the send's lock. The stored entry goes first; a failed write leaves the row as it was.
            val operation = stopped.operation
            viewModelScope.launch {
                val removed = queue.locked(currentTarget.account, operation) {
                    outboxStore.update(currentTarget.account, currentTarget.conversation) { list ->
                        list.filterNot { it.id == id && it.operation == operation }
                    }
                }
                if (removed !is ClientResult.Ready) return@launch
                if (outbox[id] === stopped) outbox.remove(id)
                if (target == currentTarget) publish()
                withContext(Dispatchers.IO + NonCancellable) { stopped.staged.forEach { it.file.delete() } }
            }
            return
        }
        val job = deleteJob(id) ?: return
        viewModelScope.launch {
            if (queue.removeDelete(currentTarget.account, job.operation)) {
                launch(Dispatchers.IO) { job.media.forEach { File(it.path).delete() } }
            }
        }
    }

    /** The delete for everyone shown as row [id] of the open conversation. */
    private fun deleteJob(id: String): DeleteJob? {
        val currentTarget = target ?: return null
        return queue.deleting.value.values.firstOrNull {
            it.account == currentTarget.account && it.conversation == currentTarget.conversation && it.id == id
        }
    }

    private fun jobOf(
        to: Target,
        id: String,
        operation: String,
        text: String,
        sentAt: Long,
        prepares: List<String>,
        body: String?,
        media: List<QueuedMedia>
    ) = DeleteJob(to.account, id, operation, to.conversation, to.group, text, sentAt, prepares, media, body = body)

    /** Rows of the open conversation's deletes for everyone: working, undecided, or not deleted with a known id. */
    private fun deleteRows(): List<MessageItem> {
        val currentTarget = target ?: return emptyList()
        return queue.deleting.value.values
            .filter { it.account == currentTarget.account && it.conversation == currentTarget.conversation && it.id !in outbox }
            .sortedBy { it.sentAt }
            .map { job ->
                val working = job.outcome == DeleteOutcome.WORKING
                val status = if (working) AttachmentStatus.DELETING else AttachmentStatus.DELETE_FAILED
                val attachments = job.media.mapIndexed { index, item ->
                    val staged =
                        StagedMedia(
                            File(item.path),
                            item.fileName,
                            item.mime,
                            item.width,
                            item.height,
                            item.durationMs,
                            item.animated,
                            item.thumbnail,
                            item.voiceNote,
                            item.waveform
                        )
                    // The person's own staged copy, kept until the delete ends or they remove it: the row shows what it is about.
                    AttachmentItem(
                        job.id,
                        index,
                        if (item.voiceNote) AttachmentKind.FILE else kindOf(item.mime, item.fileName),
                        item.fileName,
                        item.size ?: 0L,
                        stagedAspect(staged),
                        status,
                        item.path,
                        item.mime,
                        durationMs = item.durationMs,
                        width = item.width,
                        height = item.height,
                        animatedFlag = item.animated,
                        thumbnail = item.thumbnail,
                        voiceNote = item.voiceNote,
                        voicePlayed = true,
                        waveform = item.waveform.orEmpty().toPersistentList()
                    )
                }.toPersistentList()
                MessageItem(
                    job.id,
                    "",
                    true,
                    false,
                    UiText.Data(job.text),
                    job.sentAt,
                    delivery = if (working) LocalDelivery.SENDING else LocalDelivery.FAILED,
                    attachments = attachments,
                    failure = if (working) null else uiText(R.string.chat_delete_everyone_failed),
                    failureDetail = if (job.outcome == DeleteOutcome.UNDECIDED) {
                        uiText(
                            R.string.chat_delete_everyone_maybe_reached
                        )
                    } else {
                        null
                    },
                    local = if (working) LocalRow.DELETING else LocalRow.UNDECIDED
                )
            }
    }

    /** Downloads go to the application queue, so they continue after this chat closes (session lifetime). */
    private fun download(currentTarget: Target, attachment: MediaAttachment) {
        if (session.status.value.phase != ClientPhase.OPEN) return
        watchTransfers(currentTarget)
        queue.download(currentTarget.account, attachment)
    }

    private fun watchTransfers(currentTarget: Target) {
        if (transferWatch?.isActive == true) return
        val prefix = MediaTransfers.prefix(currentTarget.account)
        transferWatch = viewModelScope.launch {
            queue.current.collect { all ->
                if (target != currentTarget) return@collect
                val changed = HashSet<String>()
                val seen = HashSet<String>()
                var uploads = false
                all.forEach { (full, state) ->
                    if (!full.startsWith(prefix)) return@forEach
                    val key = full.removePrefix(prefix)
                    if (key.startsWith(UPLOAD_PREFIX)) {
                        uploads = true
                        return@forEach
                    }
                    seen += key
                    val reference = refOf(key) ?: return@forEach
                    if (state is TransferState.Ready) {
                        located[key] = state.file.path
                        transfers.remove(key)
                        queue.forget(full)
                        changed += reference.messageId
                    } else if (transfers.put(key, state) != state) {
                        changed += reference.messageId
                    }
                }
                // Cancelled by a lock or session close: the item is downloadable again.
                transfers.keys.filter { it !in seen }.forEach { key ->
                    transfers.remove(key)
                    refOf(key)?.let { changed += it.messageId }
                }
                if (changed.isNotEmpty()) {
                    refreshAttachments(changed)
                } else if (uploads || outbox.values.any {
                        it.delivery == LocalDelivery.SENDING
                    }
                ) {
                    publish()
                }
            }
        }
    }

    private fun handOver(key: String, use: FileUse) {
        val item = refOf(key)?.let { attachmentItem(it, false) } ?: outboxAttachment(key) ?: return
        val path = item.localPath ?: return
        if (item.status != AttachmentStatus.READY) return
        viewModelScope.launch { channel.send(ChatEvent.File(path, item.mime, item.fileName, use)) }
    }

    /**
     * Stages up to 16 picked items one after another (transcoding is serial), then opens the send preview
     * (album board B28 to be drawn). Local work reports real progress; nothing is sent yet.
     */
    private fun preview(uris: List<String>, source: PickSource) {
        val currentTarget = target ?: return
        if (uris.isEmpty() || session.status.value.phase != ClientPhase.OPEN || outbox.size >= OUTBOX_LIMIT) return
        val picked = uris.take(MediaAttachment.MAX_PER_MESSAGE)
        previewCancel()
        local.update { it.copy(preview = SendPreview(preparing = true, progress = 0f)) }
        previewJob = viewModelScope.launch {
            val refusals = HashSet<StageRefusal>()
            var stagingFailed = false
            picked.forEachIndexed { index, uri ->
                val result: StageResult? = when (source) {
                    PickSource.PHOTO -> stager.visual(currentTarget.account, uri) { fraction ->
                        local.update { it.copy(preview = it.preview?.copy(progress = (index + fraction.coerceIn(0f, 1f)) / picked.size)) }
                    }
                    PickSource.CAMERA -> stager.camera(currentTarget.account, uri)?.let { StageResult.Staged(it) }
                    PickSource.FILE -> stager.file(currentTarget.account, uri)?.let { StageResult.Staged(it) }
                }
                if (target != currentTarget) {
                    (result as? StageResult.Staged)?.media?.file?.delete()
                    return@launch
                }
                when (result) {
                    is StageResult.Staged -> previewItems += result.media
                    is StageResult.Refused -> refusals += result.reason
                    null -> stagingFailed = true
                }
                publishPreview(preparing = index < picked.lastIndex, progress = (index + 1f) / picked.size, refusals = refusals)
            }
            if (previewItems.isEmpty() && (refusals.isNotEmpty() || stagingFailed)) {
                local.update {
                    it.copy(
                        preview = null,
                        problem = if (refusals.isNotEmpty()) refusalText(refusals) else uiText(R.string.chat_media_not_staged)
                    )
                }
            }
        }
    }

    private fun publishPreview(preparing: Boolean, progress: Float?, refusals: Set<StageRefusal> = emptySet()) {
        val rows = previewItems.mapIndexed { index, staged ->
            PreviewItem(index, kindOf(staged.mime, staged.fileName), staged.file.path, staged.fileName, staged.size)
        }.toPersistentList()
        local.update { state ->
            state.copy(
                preview = (state.preview ?: SendPreview()).copy(
                    items = rows,
                    preparing = preparing,
                    progress = progress,
                    problem = if (refusals.isEmpty()) state.preview?.problem else refusalText(refusals)
                )
            )
        }
    }

    private fun previewRemove(index: Int) {
        if (local.value.preview?.preparing != false || index !in previewItems.indices) return
        previewItems.removeAt(index).file.delete()
        if (previewItems.isEmpty()) previewCancel() else publishPreview(preparing = false, progress = null)
    }

    /** Moves item [index] one place towards the start of the album. */
    private fun previewMove(index: Int) {
        if (local.value.preview?.preparing != false || index !in 1 until previewItems.size) return
        previewItems.add(index - 1, previewItems.removeAt(index))
        publishPreview(preparing = false, progress = null)
    }

    private fun previewSend() {
        val currentTarget = target ?: return
        val sheet = local.value.preview ?: return
        if (sheet.preparing || previewItems.isEmpty() || outbox.size >= OUTBOX_LIMIT) return
        val operation = UUID.randomUUID().toString()
        val id = LOCAL_PREFIX + operation
        val nowMs = clockMs()
        outbox[id] = Outgoing(
            operation,
            sheet.caption,
            nowMs / 1000L,
            LocalDelivery.SENDING,
            staged = previewItems.toList(),
            baselineOwnIds = currentOwnIds(),
            sentAtMs = nowMs,
            anchorId = window.lastOrNull()?.id
        )
        previewItems.clear()
        local.update { it.copy(preview = null) }
        publish()
        deliver(currentTarget, id)
    }

    /**
     * Stages a bundled sticker directly via [MediaStager.sticker] (bypassing photo normalization and
     * caption preview) and immediately submits it through the standard outbox/media pipeline.
     */
    private fun sendSticker(packId: String, stickerId: String) {
        val currentTarget = target ?: return
        if (!local.value.canSend || session.status.value.phase != ClientPhase.OPEN || outbox.size >= OUTBOX_LIMIT) return
        val generation = session.status.value.generation
        viewModelScope.launch {
            val staged = stager.sticker(currentTarget.account, packId, stickerId)
            if (target != currentTarget || generation != session.status.value.generation) {
                staged?.file?.delete()
                return@launch
            }
            if (staged == null) {
                local.update { it.copy(problem = uiText(R.string.chat_sticker_send_failed)) }
                return@launch
            }
            if (outbox.size >= OUTBOX_LIMIT) {
                staged.file.delete()
                return@launch
            }
            val operation = UUID.randomUUID().toString()
            val id = LOCAL_PREFIX + operation
            val nowMs = clockMs()
            outbox[id] = Outgoing(
                operation = operation,
                text = "",
                sentAt = nowMs / 1000L,
                delivery = LocalDelivery.SENDING,
                staged = listOf(staged),
                baselineOwnIds = currentOwnIds(),
                sentAtMs = nowMs,
                anchorId = window.lastOrNull()?.id
            )
            local.update { it.copy(problem = null) }
            publish()
            deliver(currentTarget, id)
        }
    }

    /**
     * Moves a recorded `.m4a` voice note into the account's managed outbox and submits it immediately
     * with `voiceNote = true`, integer `durationMs`, and normalized 64-bar `waveform`.
     */
    private fun sendVoiceNote(action: ChatAction.SendVoiceNote) {
        val source = File(action.path)
        val currentTarget = target
        if (currentTarget == null ||
            !local.value.canSend ||
            session.status.value.phase != ClientPhase.OPEN ||
            outbox.size >= OUTBOX_LIMIT ||
            action.durationMs < VoiceNoteSpec.MIN_DURATION_MS
        ) {
            viewModelScope.launch(Dispatchers.IO) { source.delete() }
            return
        }
        val generation = session.status.value.generation
        viewModelScope.launch {
            if (!source.isFile || source.length() <= 0L) {
                withContext(Dispatchers.IO) { source.delete() }
                return@launch
            }
            val outboxCopy = media.copyToOutbox(currentTarget.account, source, action.fileName, action.mime)
            val copied = if (outboxCopy != null && outboxCopy.file.isFile) {
                withContext(Dispatchers.IO) { source.delete() }
                outboxCopy
            } else {
                StagedMedia(file = source, fileName = action.fileName, mime = action.mime)
            }
            if (target != currentTarget || generation != session.status.value.generation || outbox.size >= OUTBOX_LIMIT) {
                withContext(Dispatchers.IO) { copied.file.delete() }
                return@launch
            }
            val staged = copied.copy(
                width = null,
                height = null,
                durationMs = action.durationMs.coerceIn(VoiceNoteSpec.MIN_DURATION_MS, VoiceNoteSpec.MAX_WIRE_DURATION_MS),
                animated = null,
                thumbnail = null,
                voiceNote = true,
                waveform = VoiceNoteSpec.sanitizeWireWaveform(action.waveform)
            )
            val operation = UUID.randomUUID().toString()
            val id = LOCAL_PREFIX + operation
            val nowMs = clockMs()
            outbox[id] = Outgoing(
                operation = operation,
                text = "",
                sentAt = nowMs / 1000L,
                delivery = LocalDelivery.SENDING,
                staged = listOf(staged),
                baselineOwnIds = currentOwnIds(),
                sentAtMs = nowMs,
                anchorId = window.lastOrNull()?.id
            )
            local.update {
                it.copy(
                    problem = null,
                    composer = if (it.composer == ComposerMode.REPLY) ComposerMode.SEND else it.composer,
                    actionTarget = if (it.composer == ComposerMode.REPLY) null else it.actionTarget,
                    expectedRevision = if (it.composer == ComposerMode.REPLY) 0 else it.expectedRevision
                )
            }
            publish()
            deliver(currentTarget, id)
        }
    }

    /** Downloads/decrypts a voice note into app-private media storage without opening an external viewer. */
    private fun fetchVoiceNote(key: String) {
        val currentTarget = target ?: return
        val attachment = refOf(key) ?: return
        val item = attachmentItem(attachment, referenceOwn[key] == true)
        when (item.status) {
            AttachmentStatus.READY -> {
                val missing = item.localPath.isNullOrEmpty() || !java.io.File(item.localPath).isFile
                if (missing) {
                    located.remove(key)
                    transfers[key] = TransferState.Queued
                    refreshAttachments(setOf(attachment.messageId))
                    download(currentTarget, attachment)
                }
            }
            AttachmentStatus.AVAILABLE, AttachmentStatus.FAILED, AttachmentStatus.HIDDEN, AttachmentStatus.WAITING -> {
                if (transfers[key] is TransferState.Failed) {
                    transfers[key] = TransferState.Queued
                    refreshAttachments(setOf(attachment.messageId))
                }
                download(currentTarget, attachment)
            }
            AttachmentStatus.PAUSED -> resumeTransfer(key)
            else -> Unit
        }
    }

    /** Monotonically marks an incoming voice note as played locally and dispatches `message.voice_played`. */
    private fun markVoicePlayed(messageId: String) {
        val currentTarget = target ?: return
        var changed = false
        references.entries.forEach { (key, ref) ->
            if (ref.messageId == messageId && ref.voiceNote && !ref.voicePlayed) {
                references[key] = ref.copy(voicePlayed = true)
                changed = true
            }
        }
        if (changed) {
            refreshAttachments(setOf(messageId))
        }
        viewModelScope.launch {
            history.markVoicePlayed(currentTarget.account, currentTarget.conversation, messageId)
        }
    }

    private fun scrubLocalVoiceTranscript(messageId: String) {
        transcribeJobs.remove(messageId)?.cancel()
        voiceTranscriptStates.remove(messageId)
        collapsedTranscriptIds.remove(messageId)
    }

    private fun refreshVoiceTranscriptRow(messageId: String) {
        val nextState = voiceTranscriptStates[messageId]
        val collapsed = messageId in collapsedTranscriptIds
        var updated = false
        for (index in window.indices) {
            val row = window[index] as? MessageItem ?: continue
            if (row.id != messageId || row.deleted) continue
            val resolved = nextState ?: row.voiceTranscript
            if (row.voiceTranscript != resolved || row.voiceTranscriptCollapsed != collapsed) {
                window[index] = row.copy(
                    voiceTranscript = resolved,
                    voiceTranscriptCollapsed = collapsed
                )
                updated = true
            }
        }
        if (updated) publish()
    }

    private fun applyVoiceTranscriptSignal(current: Target, update: VoiceTranscriptSignal) {
        if (update.conversationId != null && update.conversationId != current.conversation) return
        val mid = update.messageId
        val activeJob = transcribeJobs[mid]?.isActive == true
        if (update.status == VoiceTranscriptStatus.READY && update.text.isNullOrBlank()) {
            // Durable journal notification intentionally omits transcript plaintext (`text == null`).
            // Never overwrite an already-settled `Ready(text)` state; when no local RPC is active, clear any
            // transient `Loading` override and reload once so SQLCipher hydration populates `Ready(text)`.
            if (activeJob) return
            val existingReady = voiceTranscriptStates[mid] is VoiceTranscriptUiState.Ready ||
                window.asSequence().filterIsInstance<MessageItem>()
                    .firstOrNull { it.id == mid }?.voiceTranscript is VoiceTranscriptUiState.Ready
            if (existingReady) return
            if (voiceTranscriptStates[mid] is VoiceTranscriptUiState.Loading) {
                voiceTranscriptStates.remove(mid)
            }
            if (request?.isActive == true) needsRefresh = true else read()
            return
        }
        val uiState = update.toUiState()
        voiceTranscriptStates[mid] = uiState
        if (uiState is VoiceTranscriptUiState.Ready) {
            collapsedTranscriptIds.remove(mid)
        }
        refreshVoiceTranscriptRow(mid)
    }

    private fun transcribeVoiceNote(messageId: String, force: Boolean) {
        val currentTarget = target ?: return
        if (local.value.selectedId != null) {
            local.update { it.copy(selectedId = null) }
        }
        if (session.status.value.phase != ClientPhase.OPEN) return
        if (messageId.isBlank() || messageId.startsWith(LOCAL_PREFIX)) return
        val existingRow = window.asSequence().filterIsInstance<MessageItem>().firstOrNull { it.id == messageId }
        if (existingRow?.deleted == true) return
        val currentState = voiceTranscriptStates[messageId] ?: existingRow?.voiceTranscript ?: VoiceTranscriptUiState.Idle
        if (!force && currentState is VoiceTranscriptUiState.Ready) {
            if (collapsedTranscriptIds.remove(messageId)) {
                refreshVoiceTranscriptRow(messageId)
            }
            return
        }
        if (!force && transcribeJobs[messageId]?.isActive == true) return
        transcribeJobs.remove(messageId)?.cancel()
        collapsedTranscriptIds.remove(messageId)
        val initialLoading = (currentState as? VoiceTranscriptUiState.Loading) ?: VoiceTranscriptUiState.Loading(null)
        voiceTranscriptStates[messageId] = initialLoading
        refreshVoiceTranscriptRow(messageId)
        val localeTag = cardLook.locale.ifBlank { java.util.Locale.getDefault().toLanguageTag() }
        val jobSlot = arrayOfNulls<Job>(1)
        val job = viewModelScope.launch {
            try {
                val cachedVoicePath = existingRow?.attachments?.firstOrNull { it.voiceNote }?.let { att ->
                    att.localPath ?: located[att.key]
                } ?: references.values.firstOrNull { it.messageId == messageId && it.voiceNote }?.let { ref ->
                    withContext(Dispatchers.IO) { media.localFile(currentTarget.account, ref)?.path }
                }
                val res = if (cachedVoicePath != null) {
                    history.transcribeVoiceNote(
                        account = currentTarget.account,
                        conversation = currentTarget.conversation,
                        message = messageId,
                        uiLocale = localeTag,
                        languageHint = "auto",
                        force = force,
                        localAudioPath = cachedVoicePath
                    )
                } else {
                    history.transcribeVoiceNote(
                        account = currentTarget.account,
                        conversation = currentTarget.conversation,
                        message = messageId,
                        uiLocale = localeTag,
                        languageHint = "auto",
                        force = force
                    )
                }
                if (target != currentTarget || session.status.value.phase != ClientPhase.OPEN) return@launch
                voiceTranscriptStates[messageId] = when (res) {
                    is ClientResult.Ready -> res.value.toUiState()
                    is ClientResult.Failed -> VoiceTranscriptUiState.Failed(
                        MediaRefusals.code(res.problem) ?: res.problem.statusName ?: res.problem.check ?: "transcribe_failed"
                    )
                    is ClientResult.Unavailable ->
                        VoiceTranscriptUiState.Failed(res.reason.name.lowercase(java.util.Locale.ROOT))
                }
                refreshVoiceTranscriptRow(messageId)
            } finally {
                val self = jobSlot[0]
                if (self != null && transcribeJobs[messageId] === self) {
                    transcribeJobs.remove(messageId)
                }
            }
        }
        if (job.isActive) {
            jobSlot[0] = job
            transcribeJobs[messageId] = job
        }
    }

    private fun toggleVoiceTranscript(messageId: String) {
        if (local.value.selectedId != null) {
            local.update { it.copy(selectedId = null) }
        }
        if (messageId.isBlank()) return
        val existingRow = window.asSequence().filterIsInstance<MessageItem>().firstOrNull { it.id == messageId } ?: return
        val currentState = voiceTranscriptStates[messageId] ?: existingRow.voiceTranscript
        if (currentState !is VoiceTranscriptUiState.Ready) return
        if (!collapsedTranscriptIds.add(messageId)) {
            collapsedTranscriptIds.remove(messageId)
        }
        refreshVoiceTranscriptRow(messageId)
    }

    private fun copyVoiceTranscript(messageId: String) {
        if (local.value.selectedId != null) {
            local.update { it.copy(selectedId = null) }
        }
        val existingRow = window.asSequence().filterIsInstance<MessageItem>().firstOrNull { it.id == messageId } ?: return
        if (existingRow.deleted) return
        val ready = (voiceTranscriptStates[messageId] ?: existingRow.voiceTranscript) as? VoiceTranscriptUiState.Ready ?: return
        if (ready.text.isNotBlank()) {
            viewModelScope.launch { channel.send(ChatEvent.Copy(ready.text)) }
        }
    }

    private fun previewCancel() {
        previewJob?.cancel()
        previewJob = null
        previewItems.forEach { it.file.delete() }
        previewItems.clear()
        if (local.value.preview != null) local.update { it.copy(preview = null) }
    }

    /**
     * The conversation gallery (board B29 to be drawn): a client-side filter over the paged message
     * source until the SDK can filter by media. It follows the `next_before` cursor,
     * reads a few pages per request until it has something to show, and keeps a bounded window.
     */
    private fun openGallery() {
        if (target == null || session.status.value.phase != ClientPhase.OPEN) return
        closeGallery()
        local.update { it.copy(gallery = GallerySheet(), selectedId = null) }
        galleryCursor = null
        loadGallery(first = true)
    }

    private fun loadGallery(first: Boolean = false) {
        val currentTarget = target ?: return
        val sheet = local.value.gallery ?: return
        if (galleryJob?.isActive == true || (!first && galleryCursor == null) || galleryRefs.size >= GALLERY_WINDOW) return
        local.update { it.copy(gallery = sheet.copy(loading = true, problem = null)) }
        galleryJob = viewModelScope.launch {
            var cursor = galleryCursor
            var pages = 0
            var added = 0
            while (pages < GALLERY_PAGES_PER_LOAD && added < GALLERY_BATCH) {
                val result = history.page(currentTarget.account, currentTarget.conversation, cursor)
                if (target != currentTarget || local.value.gallery == null) return@launch
                val page = when (result) {
                    is ClientResult.Ready -> result.value
                    is ClientResult.Failed -> {
                        local.update {
                            it.copy(
                                gallery = it.gallery?.copy(
                                    loading = false,
                                    problem = failureSentence(
                                        result.problem.code,
                                        result.problem.statusName,
                                        result.problem.check
                                    )
                                )
                            )
                        }
                        return@launch
                    }
                    is ClientResult.Unavailable -> {
                        galleryCursor = null
                        break
                    }
                }
                pages++
                val fresh = page.rows.asReversed().filterIsInstance<MessageSummary>().filter { !it.deleted }
                    .flatMap { it.attachments }.filter { keyOf(it) !in galleryRefs }
                val files = media.locate(currentTarget.account, fresh)
                if (target != currentTarget) return@launch
                fresh.forEachIndexed { index, attachment ->
                    if (galleryRefs.size >= GALLERY_WINDOW) return@forEachIndexed
                    val key = keyOf(attachment)
                    galleryRefs[key] = attachment
                    files.getOrNull(index)?.let { located[key] = it.path }
                    if (attachment.kind == MediaKind.FILE) galleryFiles += key else galleryMedia += key
                    added++
                }
                cursor = page.older
                galleryCursor = cursor
                if (cursor == null || galleryRefs.size >= GALLERY_WINDOW) break
            }
            val more = galleryCursor != null && galleryRefs.size < GALLERY_WINDOW
            local.update { it.copy(gallery = it.gallery?.copy(loading = false, hasMore = more)) }
            publishGallery()
        }
    }

    /** Re-maps the shown tab from the window; mapping is per item, never a filter over the whole window. */
    private fun publishGallery() {
        val sheet = local.value.gallery ?: return
        val keys = if (sheet.tab == GalleryTab.FILES) galleryFiles else galleryMedia
        val items = keys.mapNotNull { key -> galleryRefs[key]?.let { attachmentItem(it, false) } }.toPersistentList()
        local.update { it.copy(gallery = it.gallery?.copy(items = items)) }
    }

    private fun refreshGallery(messages: Set<String>) {
        val sheet = local.value.gallery ?: return
        if (sheet.items.none { it.messageId in messages }) return
        publishGallery()
    }

    private fun closeGallery() {
        galleryJob?.cancel()
        galleryJob = null
        galleryRefs.clear()
        galleryMedia.clear()
        galleryFiles.clear()
        galleryCursor = null
        if (local.value.gallery != null) local.update { it.copy(gallery = null) }
    }

    private fun recordSurfaceFacts(page: TimelinePage) {
        if (page.surfaceReactions.isNotEmpty()) {
            surfaceReactions.putAll(page.surfaceReactions)
        }
        if (page.surfaceOwn.isNotEmpty()) {
            surfaceOwn.putAll(page.surfaceOwn)
        }
        if (page.tombstonedSurfaceMessageIds.isNotEmpty()) {
            tombstonedSurfaceIds.addAll(page.tombstonedSurfaceMessageIds)
            val currentAccount = target?.account
            val removedRefs = cardRefs.values
                .filter { meta -> meta.messageId != null && meta.messageId in tombstonedSurfaceIds }
                .map { it.ref }
            if (removedRefs.isNotEmpty()) {
                removedRefs.forEach { ref -> cardRefs.remove(ref) }
                if (currentAccount != null) {
                    viewModelScope.launch { removedRefs.forEach { ref -> cards.dispose(currentAccount, ref) } }
                }
            }
        }
    }

    /**
     * Reads the conversation's agent surfaces (`surface.list`, following its cursor) and shows each card the runtime
     * does not hold yet. The runtime keeps every held card current and reports changes through [CardSessionRepository.revision].
     */
    private fun loadCards(currentTarget: Target) {
        if (cardJob?.isActive == true) return
        cardJob = viewModelScope.launch {
            var cursor: String? = null
            var changed = false
            repeat(CARD_PAGES) {
                val listed = cards.page(currentTarget.account, currentTarget.conversation, cursor)
                val page = (listed as? ClientResult.Ready)?.value ?: return@repeat
                for (meta in page.rows) {
                    if (meta.messageId != null && meta.messageId in tombstonedSurfaceIds) continue
                    if (cardRefs[meta.ref] != meta) {
                        cardRefs[meta.ref] = meta
                        changed = true
                    }
                    if (cards.state(currentTarget.account, meta.ref) == null) {
                        if (target != currentTarget) return@launch
                        cards.show(currentTarget.account, meta.ref, cardLook.locale, cardLook.dark)
                    }
                }
                cursor = page.next ?: return@repeat
            }
            // The window is by creation time, not by the directory order of the pages.
            while (cardRefs.size > CARD_WINDOW) {
                val oldest = cardRefs.values.minByOrNull { it.createdAt ?: Long.MAX_VALUE } ?: break
                cardRefs.remove(oldest.ref)
                cards.dispose(currentTarget.account, oldest.ref)
            }
            if (changed && target == currentTarget) {
                publish()
                reconcileReadWatermark(currentTarget)
            }
        }
    }

    private fun normalizeTimelineSeconds(raw: Long?): Long? =
        raw?.takeIf { it > 0L }?.let { if (it > EPOCH_MILLIS_THRESHOLD) it / 1_000L else it }

    /** Places each card by its creation time; the window is already in reading order. */
    private fun withCards(rows: List<TimelineItem>): List<TimelineItem> {
        if (cardRefs.isEmpty()) return rows
        val account = target?.account ?: return rows
        val out = ArrayList<TimelineItem>(rows.size + cardRefs.size)
        out.addAll(rows)
        cardRefs.values.sortedBy { normalizeTimelineSeconds(it.createdAt) ?: Long.MAX_VALUE }.forEach { meta ->
            val item = cards.state(account, meta.ref)?.let { cardItem(meta, it) } ?: return@forEach
            val at = item.sentAt
            val later = if (at == null) -1 else out.indexOfFirst { it.sentAt?.let { sent -> sent > at } == true }
            val index = if (later < 0) out.size else later
            out.add(index, item)
        }
        return out
    }

    private fun cardItem(meta: CardSurfaceRef, state: CardState): CardItem {
        val stale = cardStale[meta.ref]
        val images = cards.images(target?.account.orEmpty())
        val wireMessageId = meta.messageId?.takeIf(::isConfirmedWireId)
        val authoritativeReactions = wireMessageId?.let { id ->
            surfaceReactions[id]?.map { ReactionCount(it.token, it.count, it.mine, it.actors.toPersistentList()) }
        }.orEmpty()
        val mergedReactions = if (wireMessageId != null) {
            reconcileDmReactions(wireMessageId, authoritativeReactions).toPersistentList()
        } else {
            persistentListOf()
        }
        val own = (wireMessageId?.let { surfaceOwn[it] } ?: meta.own) == true
        return CardItem(
            "card:" + meta.ref,
            normalizeTimelineSeconds(meta.createdAt),
            meta.ref,
            state,
            stale?.first,
            stale?.second ?: 0,
            images,
            wireMessageId,
            own,
            mergedReactions
        )
    }

    /** A control event from the timeline. A `pending_submit` is submitted once; a stale answer reverts the field. */
    private fun cardInteract(action: ChatAction.CardInteract) {
        val account = target?.account ?: return
        viewModelScope.launch {
            val sent = cards.event(account, action.ref, action.key, action.event, action.seen)
            val reply = (sent as? ClientResult.Ready)?.value
            if (reply == null) {
                // An event that was not applied must not leave the control showing a value the runtime does not hold. A
                // call that may have reached the runtime is never asked for again: a second tap could repeat it.
                revertCard(action)
                if ((sent as? ClientResult.Failed)?.problem?.outcome == ClientOutcome.UNKNOWN) {
                    local.update { it.copy(deliveryNotice = uiText(R.string.chat_card_result_unknown)) }
                } else {
                    cardNotApplied(action)
                }
                return@launch
            }
            when (reply.result) {
                "pending_submit" -> {
                    val submitted = cards.submit(account, action.ref)
                    if (submitted is ClientResult.Failed) local.update { it.copy(deliveryNotice = cardSubmitFailure(submitted.problem)) }
                }
                "stale_dropped" -> {
                    revertCard(action)
                    // The account signed out: nothing to ask again. Otherwise the drop is said, never silent.
                    if (reply.reason != CardReply.ACCOUNT_RETIRED) cardNotApplied(action)
                }
                else -> Unit
            }
        }
    }

    /**
     * A control event the card did not take: a tap or a tab change is asked for again; an input says once per interval per
     * card that it was not applied (typing would otherwise repeat the notice on every keystroke).
     */
    private fun cardNotApplied(action: ChatAction.CardInteract) {
        if (action.event !is CardEvent.Input) {
            local.update { it.copy(deliveryNotice = uiText(R.string.chat_card_tap_again)) }
            return
        }
        val now = System.nanoTime()
        val last = inputNoticeAt[action.ref]
        if (last != null && now - last < INPUT_NOTICE_INTERVAL_NANOS) return
        inputNoticeAt[action.ref] = now
        local.update { it.copy(deliveryNotice = uiText(R.string.chat_card_input_not_applied)) }
    }

    /** Tells the card the control at the action's key shows a value the runtime does not hold, so it redraws the tree value. */
    private fun revertCard(action: ChatAction.CardInteract) {
        cardStale[action.ref] = action.key to ((cardStale[action.ref]?.second ?: 0L) + 1)
        publish()
    }

    /** A link or approval answer. A link opens only after the runtime answers `opened`, and only if it is the link the sheet showed. */
    private fun cardAnswer(action: ChatAction.CardAnswer) {
        val account = target?.account ?: return
        viewModelScope.launch {
            val url = action.url
            if (url != null && (cards.state(account, action.ref)?.hostRequest?.get("url") as? JsonPrimitive)?.content != url) return@launch
            val answered = cards.slot(account, action.ref, action.slotId, action.requestId, action.token, action.outcome)
            val reply = (answered as? ClientResult.Ready)?.value
            // An answer that may have reached the runtime is never asked for again: a second answer could repeat it.
            if ((answered as? ClientResult.Failed)?.problem?.outcome == ClientOutcome.UNKNOWN) {
                local.update { it.copy(deliveryNotice = uiText(R.string.chat_card_result_unknown)) }
                return@launch
            }
            // The request changed or was decided already (typed refusal): say so; the card was read again, nothing is retried.
            if (reply?.result == "approval_changed") {
                local.update { it.copy(deliveryNotice = uiText(R.string.chat_card_request_changed)) }
                return@launch
            }
            // An answer the card did not take (dropped, or never reached the runtime) is asked for again, never lost silently.
            if (reply == null || reply.result == "stale_dropped") {
                // Dismissing a sheet needs no second try, and an account that signed out has nothing to ask again.
                val retired = reply?.reason == CardReply.ACCOUNT_RETIRED
                if (action.outcome != CardSlotOutcome.CANCEL && !retired) {
                    local.update {
                        it.copy(
                            deliveryNotice = uiText(R.string.chat_card_tap_again)
                        )
                    }
                }
                return@launch
            }
            if (url != null && reply.result == "opened") channel.send(ChatEvent.OpenUrl(url))
        }
    }

    private fun cardShow(ref: String) {
        val account = target?.account ?: return
        viewModelScope.launch { cards.show(account, ref, cardLook.locale, cardLook.dark) }
    }

    /** Out of sync: the held card is released and opened again from the latest surface. */
    private fun cardResync(ref: String) {
        val account = target?.account ?: return
        viewModelScope.launch {
            cards.dispose(account, ref)
            cards.show(account, ref, cardLook.locale, cardLook.dark)
        }
    }

    private fun cardLookChanged(locale: String, dark: Boolean) {
        if (cardLook.locale == locale && cardLook.dark == dark) return
        cardLook = CardLook(locale, dark)
        val account = target?.account ?: return
        viewModelScope.launch { cards.present(account, locale, dark) }
    }

    /** Clears all in-memory direct-chat task, approval, expansion, busy, notice, and confirmation state. */
    private fun clearTasks(republish: Boolean) {
        taskJob?.cancel()
        taskJob = null
        taskReloadPending = false
        taskWatch?.cancel()
        taskWatch = null
        taskWatchTarget = null
        taskMutationJobs.values.forEach { it.cancel() }
        taskMutationJobs.clear()
        val hadData = taskRecords.isNotEmpty() || taskPermissions.isNotEmpty() ||
            agentRunApprovals.isNotEmpty() || local.value.pendingTaskConfirm != null
        taskRecords.clear()
        taskPermissions.clear()
        settledTaskApprovals.clear()
        agentRunApprovals.clear()
        settledAgentApprovals.clear()
        lastAgentApprovalDecidedAtMs = 0L
        taskExpanded.clear()
        taskBusy.clear()
        taskDeclining.clear()
        taskNotices.clear()
        local.update { it.copy(pendingTaskConfirm = null, agentApprovals = persistentListOf()) }
        if (republish && hadData) publish()
    }

    private fun currentAgentApprovalUis(): ImmutableList<InlineAgentApprovalUi> {
        if (agentRunApprovals.isEmpty()) return persistentListOf()
        val fallbackLabel = local.value.peerName?.takeIf { it.isNotBlank() }
            ?: (local.value.title as? UiText.Data)?.value?.takeIf { it.isNotBlank() }
            ?: ""
        return agentRunApprovals.values
            .filter { it.pending && it.approvalId !in settledAgentApprovals }
            .map { item ->
                val resolvedAgent = item.agent.takeIf { it.isNotBlank() }?.let { key ->
                    local.value.reactorDirectory[key]?.name?.takeIf { n -> n.isNotBlank() } ?: fallbackLabel.ifBlank { key }
                } ?: fallbackLabel
                InlineAgentApprovalUi(
                    approvalId = item.approvalId,
                    agentLabel = resolvedAgent,
                    tool = item.tool.trim(),
                    preview = item.preview.trim(),
                    expiresAt = item.expiresAt.trim()
                )
            }
            .toPersistentList()
    }

    /** Subscribes to task and approval events while a direct chat is open and unlocked. */
    private fun ensureTaskWatch(current: Target) {
        if (current.group != null || NotepadSpec.isNotepadId(current.conversation) || tasks === UnavailableTaskDirectory) return
        if (session.status.value.phase != ClientPhase.OPEN || session.status.value.appLock == AppLockPhase.LOCKED) return
        if (taskWatchTarget == current && taskWatch?.isActive == true) return
        taskWatch?.cancel()
        taskWatchTarget = current
        taskWatch = viewModelScope.launch {
            var backoffMs = WATCH_RETRY_INITIAL_MS
            while (currentCoroutineContext().isActive && target == current) {
                if (session.status.value.phase != ClientPhase.OPEN || session.status.value.appLock == AppLockPhase.LOCKED) break
                var delivered = false
                var failed = false
                var unavailable = false
                try {
                    tasks.updates(current.account, TASK_WATCH_TOPICS).collect { result ->
                        if (target != current || session.status.value.phase != ClientPhase.OPEN ||
                            session.status.value.appLock == AppLockPhase.LOCKED
                        ) {
                            return@collect
                        }
                        when (result) {
                            is ClientResult.Ready -> {
                                delivered = true
                                backoffMs = WATCH_RETRY_INITIAL_MS
                                loadTasks(current)
                                if (request?.isActive == true) needsRefresh = true else read()
                            }
                            is ClientResult.Unavailable -> unavailable = true
                            is ClientResult.Failed -> failed = true
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    failed = true
                }
                if (unavailable || (!delivered && !failed) || !currentCoroutineContext().isActive || target != current) break
                if (session.status.value.phase != ClientPhase.OPEN || session.status.value.appLock == AppLockPhase.LOCKED) break
                if (delivered) backoffMs = WATCH_RETRY_INITIAL_MS
                delay(backoffMs)
                backoffMs = (backoffMs * 2L).coerceAtMost(WATCH_RETRY_MAX_MS)
            }
        }
    }

    /**
     * Single-flight coalesced read of `task.list`, `grant.list`, and `agent.approval.list` for a direct chat.
     * Rapid updates while a load is active coalesce into at most one trailing refresh.
     */
    private fun loadTasks(currentTarget: Target) {
        if (
            currentTarget.group != null ||
            NotepadSpec.isNotepadId(currentTarget.conversation) ||
            (tasks === UnavailableTaskDirectory && agents === UnavailableAgentDirectory)
        ) {
            return
        }
        if (target != currentTarget || session.status.value.phase != ClientPhase.OPEN ||
            session.status.value.appLock == AppLockPhase.LOCKED
        ) {
            return
        }
        if (taskJob?.isActive == true) {
            taskReloadPending = true
            return
        }
        val generation = session.status.value.generation
        taskJob = viewModelScope.launch {
            try {
                val loadedTasks = ArrayList<TaskRecord>()
                var taskCursor: String? = null
                var tasksReady = false
                if (tasks !== UnavailableTaskDirectory) {
                    for (pageIndex in 0 until TASK_PAGES) {
                        val page = tasks.taskPage(currentTarget.account, currentTarget.conversation, taskCursor)
                        if (page is ClientResult.Ready) {
                            tasksReady = true
                            loadedTasks.addAll(page.value.rows)
                            taskCursor = page.value.next ?: break
                        } else {
                            break
                        }
                    }
                }
                val loadedPerms = ArrayList<TaskPermission>()
                var permCursor: String? = null
                var permsReady = false
                if (tasks !== UnavailableTaskDirectory) {
                    for (pageIndex in 0 until PERMISSION_PAGES) {
                        val page = tasks.permissionPage(currentTarget.account, permCursor)
                        if (page is ClientResult.Ready) {
                            permsReady = true
                            loadedPerms.addAll(page.value.rows)
                            permCursor = page.value.next ?: break
                        } else {
                            break
                        }
                    }
                }
                val agentApprovalsRes = if (agents !== UnavailableAgentDirectory) {
                    agents.listApprovals(currentTarget.account, includeDecided = false)
                } else {
                    null
                }
                val agentApprovalsReady = agentApprovalsRes is ClientResult.Ready
                if (target != currentTarget || session.status.value.phase != ClientPhase.OPEN ||
                    session.status.value.generation != generation || session.status.value.appLock == AppLockPhase.LOCKED
                ) {
                    return@launch
                }
                if (!tasksReady && !permsReady && !agentApprovalsReady) return@launch
                if (tasksReady) {
                    taskRecords.clear()
                    for (record in loadedTasks) {
                        taskRecords[record.id] = record
                    }
                    taskExpanded.retainAll(taskRecords.keys)
                }
                if (permsReady) {
                    val supersededRawIds = loadedPerms.mapNotNullTo(HashSet()) { row ->
                        row.decision?.takeIf {
                            row.kind == TaskPermissionKind.APPROVAL &&
                                row.reference.startsWith("task_approval_") &&
                                it != row.reference
                        }
                    }
                    val nowEpochSecs = clockMs() / 1000L
                    val stillDecidableRefs = loadedPerms
                        .filter { it.kind == TaskPermissionKind.APPROVAL && it.decidable && it.expires !in 1..nowEpochSecs }
                        .mapTo(HashSet()) { it.reference }
                    settledTaskApprovals.retainAll(stillDecidableRefs)
                    taskPermissions.clear()
                    for (perm in loadedPerms) {
                        if (perm.kind != TaskPermissionKind.APPROVAL) continue
                        if (perm.reference in supersededRawIds) continue
                        if (perm.reference in settledTaskApprovals) continue
                        val linkedTaskId = perm.task?.takeIf { it.isNotBlank() }
                        val belongsToConversation = if (linkedTaskId != null) {
                            linkedTaskId in taskRecords
                        } else {
                            perm.conversation == currentTarget.conversation
                        }
                        if (!belongsToConversation) continue
                        val normalized = if (perm.decidable && perm.expires in 1..nowEpochSecs) {
                            perm.copy(status = "expired")
                        } else {
                            perm
                        }
                        if (linkedTaskId == null && !normalized.decidable) continue
                        taskPermissions[normalized.reference] = normalized
                    }
                }
                if (agentApprovalsRes is ClientResult.Ready) {
                    val matchingPending = agentApprovalsRes.value.filter {
                        it.pending && it.conversationId == currentTarget.conversation
                    }
                    val liveIds = matchingPending.mapTo(HashSet()) { it.approvalId }
                    settledAgentApprovals.retainAll(liveIds)
                    agentRunApprovals.clear()
                    for (item in matchingPending) {
                        if (item.approvalId !in settledAgentApprovals) {
                            agentRunApprovals[item.approvalId] = item
                        }
                    }
                }
                val validNoticeIds = HashSet<String>(taskRecords.keys).apply {
                    taskPermissions.values.forEach { add(STANDALONE_APPROVAL_PREFIX + it.reference) }
                }
                taskNotices.keys.retainAll(validNoticeIds)
                reconcileTaskConfirm()
                publish()
                reconcileReadWatermark(currentTarget)
            } finally {
                val retry = taskReloadPending
                taskReloadPending = false
                if (retry && target == currentTarget && session.status.value.phase == ClientPhase.OPEN &&
                    session.status.value.generation == generation && session.status.value.appLock != AppLockPhase.LOCKED
                ) {
                    taskJob = null
                    loadTasks(currentTarget)
                }
            }
        }
    }

    private fun reconcileTaskConfirm() {
        val confirm = local.value.pendingTaskConfirm ?: return
        val nowEpochSecs = clockMs() / 1000L
        val stillValid = when (confirm) {
            is TaskConfirm.CancelTask -> taskRecords[confirm.taskId]?.cancellable == true
            is TaskConfirm.DecideApproval -> {
                val fresh = taskPermissions[confirm.permission.reference]
                fresh != null && isApprovalDecidableNow(fresh, nowEpochSecs) && (!confirm.approve || fresh.approvable)
            }
        }
        if (!stillValid) local.update { it.copy(pendingTaskConfirm = null) }
    }

    private fun isTaskTerminal(record: TaskRecord): Boolean = record.state in TERMINAL_TASK_STATES

    private fun isApprovalDecidableNow(perm: TaskPermission, nowEpochSecs: Long = clockMs() / 1000L): Boolean {
        if (!perm.decidable) return false
        if (perm.expires in 1..nowEpochSecs) return false
        val linkedTaskId = perm.task?.takeIf { it.isNotBlank() }
        if (linkedTaskId != null) {
            val parent = taskRecords[linkedTaskId] ?: return false
            if (isTaskTerminal(parent)) return false
        }
        return true
    }

    /** Appends direct-chat [TaskItem] rows (and any unmatched pending conversation approvals) to the timeline. */
    private fun withTasks(rows: List<TimelineItem>, hasInlineAgentApprovals: Boolean = false): List<TimelineItem> {
        val current = target ?: return rows
        if (current.group != null) return rows
        if (taskRecords.isEmpty() && taskPermissions.isEmpty()) return rows
        val nowEpochSecs = clockMs() / 1000L
        val approvalsByTask = HashMap<String, MutableList<TaskPermission>>()
        val standalone = ArrayList<TaskPermission>()
        for (perm in taskPermissions.values) {
            if (perm.kind != TaskPermissionKind.APPROVAL) continue
            val linkedTaskId = perm.task?.takeIf { it.isNotBlank() }
            if (linkedTaskId != null) {
                val parent = taskRecords[linkedTaskId] ?: continue
                if (perm.decidable && isTaskTerminal(parent)) continue
                val effective = if (perm.decidable && perm.expires in 1..nowEpochSecs) {
                    perm.copy(status = "expired")
                } else {
                    perm
                }
                approvalsByTask.getOrPut(linkedTaskId) { ArrayList() }.add(effective)
            } else if (perm.conversation == current.conversation && isApprovalDecidableNow(perm, nowEpochSecs)) {
                standalone.add(perm)
            }
        }
        if (taskRecords.isEmpty() && standalone.isEmpty()) return rows
        val oldestWindowSentAt = if (older != null) {
            rows.firstNotNullOfOrNull { it.sentAt?.takeIf { s -> s > 0L } }
        } else {
            null
        }
        val withinPostApprovalGrace = lastAgentApprovalDecidedAtMs > 0L &&
            (clockMs() - lastAgentApprovalDecidedAtMs) in 0L..POST_APPROVAL_WRAPPER_GRACE_MS
        val suppressPrxPendingWrapper = hasInlineAgentApprovals ||
            settledAgentApprovals.isNotEmpty() ||
            withinPostApprovalGrace
        val taskItems = ArrayList<TaskItem>(taskRecords.size + standalone.size)
        for (record in taskRecords.values) {
            val linked = approvalsByTask[record.id].orEmpty()
                .sortedByDescending { it.decidable }
                .toPersistentList()
            if (suppressPrxPendingWrapper && linked.isEmpty() && isRedundantPrxApprovalWrapperTask(record)) continue
            val normalizedAt = normalizeTimelineSeconds(record.createdAt)
            val olderTerminal = oldestWindowSentAt != null &&
                isTaskTerminal(record) &&
                linked.none { it.decidable } &&
                normalizedAt != null &&
                normalizedAt < oldestWindowSentAt
            if (olderTerminal) continue
            taskItems += TaskItem(
                id = TASK_PREFIX + record.id,
                sentAt = normalizedAt,
                task = record,
                approvals = linked,
                expanded = record.id in taskExpanded,
                busy = record.id in taskBusy,
                declining = record.id in taskDeclining,
                notice = taskNotices[record.id]
            )
        }
        for (perm in standalone) {
            val syntheticId = STANDALONE_APPROVAL_PREFIX + perm.reference
            val placeholderRecord = TaskRecord(
                id = syntheticId,
                conversation = current.conversation,
                version = 0uL,
                title = "",
                state = "needs_me",
                requester = perm.requester,
                assignee = perm.assignee.orEmpty(),
                steps = emptyList(),
                result = null,
                pendingResolution = true,
                stalled = false
            )
            taskItems += TaskItem(
                id = TASK_PREFIX + syntheticId,
                sentAt = null,
                task = placeholderRecord,
                approvals = persistentListOf(perm),
                expanded = false,
                busy = syntheticId in taskBusy,
                notice = taskNotices[syntheticId],
                standaloneApproval = true
            )
        }
        if (taskItems.isEmpty()) return rows
        taskItems.sortBy { it.sentAt ?: Long.MAX_VALUE }
        val out = ArrayList<TimelineItem>(rows.size + taskItems.size)
        out.addAll(rows)
        for (item in taskItems) {
            val at = item.sentAt
            val later = if (at == null) -1 else out.indexOfFirst { it.sentAt?.let { sent -> sent > at } == true }
            val index = if (later < 0) out.size else later
            out.add(index, item)
        }
        return out
    }

    private fun toggleTaskSteps(taskId: String) {
        if (taskId !in taskRecords) return
        if (!taskExpanded.add(taskId)) taskExpanded.remove(taskId)
        publish()
    }

    private fun requestTaskCancel(taskId: String) {
        val current = target?.takeIf { it.group == null } ?: return
        if (session.status.value.phase != ClientPhase.OPEN || session.status.value.appLock == AppLockPhase.LOCKED) return
        val record = taskRecords[taskId] ?: return
        if (!record.cancellable || taskId in taskBusy || record.conversation != current.conversation) return
        taskNotices.remove(taskId)
        local.update { it.copy(pendingTaskConfirm = TaskConfirm.CancelTask(taskId, record.title)) }
    }

    private fun requestTaskApprovalDecision(taskId: String, reference: String, approve: Boolean) {
        val current = target?.takeIf { it.group == null } ?: return
        if (session.status.value.phase != ClientPhase.OPEN || session.status.value.appLock == AppLockPhase.LOCKED) return
        if (taskId in taskBusy) return
        val perm = taskPermissions[reference] ?: return
        val validOwner = perm.task == taskId ||
            (perm.task.isNullOrBlank() && taskId == STANDALONE_APPROVAL_PREFIX + reference && perm.conversation == current.conversation)
        if (!validOwner) return
        // Fail-closed validation before calling the SDK; single-tap direct submission with zero secondary confirmation trap.
        if (!isApprovalDecidableNow(perm)) {
            settledTaskApprovals.add(reference)
            taskPermissions.remove(reference)
            taskNotices.remove(taskId)
            publish()
            loadTasks(current)
            return
        }
        if (approve && !perm.approvable) {
            taskNotices[taskId] = uiText(R.string.chat_task_approval_remote_app_only)
            publish()
            return
        }
        decideTaskApproval(taskId, perm, approve)
    }

    private fun confirmTaskAction() {
        val confirm = local.value.pendingTaskConfirm ?: return
        local.update { it.copy(pendingTaskConfirm = null) }
        when (confirm) {
            is TaskConfirm.CancelTask -> mutateTask(confirm.taskId, TaskDecision.CANCEL)
            is TaskConfirm.DecideApproval -> decideTaskApproval(confirm.taskId, confirm.permission, confirm.approve)
        }
    }

    private fun decideAgentRunApproval(approvalId: String, approve: Boolean) {
        val current = target?.takeIf { it.group == null } ?: return
        if (session.status.value.phase != ClientPhase.OPEN || session.status.value.appLock == AppLockPhase.LOCKED) return
        val existing = agentRunApprovals[approvalId] ?: return
        val generation = session.status.value.generation
        // Immediate optimistic dismissal so tapping Approve or Deny settles the card instantly.
        settledAgentApprovals.add(approvalId)
        lastAgentApprovalDecidedAtMs = clockMs()
        agentRunApprovals.remove(approvalId)
        local.update { it.copy(problem = null) }
        publish()
        viewModelScope.launch {
            val result = agents.decideApproval(current.account, approvalId, approve)
            if (target != current || session.status.value.phase != ClientPhase.OPEN ||
                session.status.value.generation != generation || session.status.value.appLock == AppLockPhase.LOCKED
            ) {
                return@launch
            }
            when (result) {
                is ClientResult.Ready -> {
                    loadTasks(current)
                    if (request?.isActive == true) needsRefresh = true else read()
                }
                is ClientResult.Failed -> {
                    if (isStaleApprovalProblem(result.problem)) {
                        // Already decided / expired / not found: keep evicted permanently and re-sync list.
                        loadTasks(current)
                    } else {
                        settledAgentApprovals.remove(approvalId)
                        if (settledAgentApprovals.isEmpty()) lastAgentApprovalDecidedAtMs = 0L
                        agentRunApprovals[approvalId] = existing
                        local.update {
                            it.copy(
                                problem = if (result.problem.outcome == ClientOutcome.UNKNOWN) {
                                    uiText(R.string.chat_task_outcome_unknown)
                                } else {
                                    failureSentence(result.problem.code, result.problem.statusName, result.problem.check)
                                }
                            )
                        }
                        publish()
                    }
                }
                is ClientResult.Unavailable -> {
                    settledAgentApprovals.remove(approvalId)
                    if (settledAgentApprovals.isEmpty()) lastAgentApprovalDecidedAtMs = 0L
                    agentRunApprovals[approvalId] = existing
                    local.update { it.copy(problem = uiText(R.string.chat_task_unavailable)) }
                    publish()
                }
            }
        }
    }

    private fun mutateTask(taskId: String, decision: TaskDecision) {
        val current = target?.takeIf { it.group == null } ?: return
        if (session.status.value.phase != ClientPhase.OPEN || session.status.value.appLock == AppLockPhase.LOCKED) return
        val record = taskRecords[taskId] ?: return
        if (taskId in taskBusy) return
        if (decision == TaskDecision.CANCEL && !record.cancellable) return
        if (decision != TaskDecision.CANCEL && !record.decidable) return
        val retained = tasks.pending(current.account)
        val attempt = if (retained != null && retained.expected.id == record.id && retained.decision == decision) {
            retained
        } else {
            TaskAttempt(UUID.randomUUID().toString(), record, decision)
        }
        val generation = session.status.value.generation
        taskBusy.add(taskId)
        if (decision == TaskDecision.DECLINE) taskDeclining.add(taskId) else taskDeclining.remove(taskId)
        taskNotices.remove(taskId)
        publish()
        taskMutationJobs[taskId]?.cancel()
        taskMutationJobs[taskId] = viewModelScope.launch {
            try {
                val result = tasks.mutate(current.account, attempt)
                if (target != current || session.status.value.phase != ClientPhase.OPEN ||
                    session.status.value.generation != generation || session.status.value.appLock == AppLockPhase.LOCKED
                ) {
                    return@launch
                }
                taskBusy.remove(taskId)
                taskDeclining.remove(taskId)
                when (result) {
                    is ClientResult.Ready -> {
                        if (result.value.pending) {
                            taskNotices[taskId] = uiText(R.string.chat_task_outcome_pending)
                        } else {
                            taskNotices.remove(taskId)
                        }
                        publish()
                        loadTasks(current)
                    }
                    is ClientResult.Failed -> {
                        taskNotices[taskId] = if (result.problem.outcome == ClientOutcome.UNKNOWN) {
                            uiText(R.string.chat_task_outcome_unknown)
                        } else {
                            failureSentence(result.problem.code, result.problem.statusName, result.problem.check)
                        }
                        publish()
                        val code = result.problem.statusName ?: result.problem.check
                        if (result.problem.outcome != ClientOutcome.UNKNOWN &&
                            (result.problem.code == 18 || code in STALE_APPROVAL_CODES)
                        ) {
                            loadTasks(current)
                        }
                    }
                    is ClientResult.Unavailable -> {
                        taskNotices[taskId] = uiText(R.string.chat_task_unavailable)
                        publish()
                    }
                }
            } finally {
                taskMutationJobs.remove(taskId)
                taskDeclining.remove(taskId)
                if (taskBusy.remove(taskId) && target == current) publish()
            }
        }
    }

    private fun decideTaskApproval(taskId: String, expected: TaskPermission, approve: Boolean) {
        val current = target?.takeIf { it.group == null } ?: return
        if (session.status.value.phase != ClientPhase.OPEN || session.status.value.appLock == AppLockPhase.LOCKED) return
        if (taskId in taskBusy) return
        // Re-check fail-closed guards before issuing any SDK approval mutation.
        if (!isApprovalDecidableNow(expected)) {
            settledTaskApprovals.add(expected.reference)
            taskPermissions.remove(expected.reference)
            taskNotices.remove(taskId)
            publish()
            loadTasks(current)
            return
        }
        if (approve && !expected.approvable) {
            taskNotices[taskId] = uiText(R.string.chat_task_approval_remote_app_only)
            publish()
            return
        }
        val generation = session.status.value.generation
        // Immediate optimistic removal so the inline approval block dismisses on single tap.
        settledTaskApprovals.add(expected.reference)
        val evictedPerm = taskPermissions.remove(expected.reference)
        taskBusy.add(taskId)
        if (!approve) taskDeclining.add(taskId) else taskDeclining.remove(taskId)
        taskNotices.remove(taskId)
        publish()
        taskMutationJobs[taskId]?.cancel()
        taskMutationJobs[taskId] = viewModelScope.launch {
            try {
                val result = tasks.decideApproval(current.account, expected, approve)
                if (target != current || session.status.value.phase != ClientPhase.OPEN ||
                    session.status.value.generation != generation || session.status.value.appLock == AppLockPhase.LOCKED
                ) {
                    return@launch
                }
                taskBusy.remove(taskId)
                taskDeclining.remove(taskId)
                when (result) {
                    is ClientResult.Ready -> {
                        taskNotices.remove(taskId)
                        publish()
                        loadTasks(current)
                    }
                    is ClientResult.Failed -> {
                        if (result.problem.outcome != ClientOutcome.UNKNOWN && isStaleApprovalProblem(result.problem)) {
                            // Evict stale / expired / already-decided / not-found approval cleanly and refresh.
                            taskNotices.remove(taskId)
                            publish()
                            loadTasks(current)
                        } else {
                            settledTaskApprovals.remove(expected.reference)
                            evictedPerm?.let { taskPermissions[it.reference] = it }
                            taskNotices[taskId] = if (result.problem.outcome == ClientOutcome.UNKNOWN) {
                                uiText(R.string.chat_task_outcome_unknown)
                            } else {
                                failureSentence(result.problem.code, result.problem.statusName, result.problem.check)
                            }
                            publish()
                        }
                    }
                    is ClientResult.Unavailable -> {
                        settledTaskApprovals.remove(expected.reference)
                        evictedPerm?.let { taskPermissions[it.reference] = it }
                        taskNotices[taskId] = uiText(R.string.chat_task_unavailable)
                        publish()
                    }
                }
            } finally {
                taskMutationJobs.remove(taskId)
                taskDeclining.remove(taskId)
                if (taskBusy.remove(taskId) && target == current) publish()
            }
        }
    }

    private fun isStaleApprovalProblem(problem: ClientProblem): Boolean {
        if (problem.code == 18) return true
        val tokens = listOfNotNull(problem.statusName, problem.check, problem.cause)
            .map { it.lowercase(java.util.Locale.ROOT) }
        return tokens.any { token ->
            token in STALE_APPROVAL_CODES ||
                "approval_already_decided" in token ||
                "approval_expired" in token ||
                "approval_not_found" in token ||
                "already_decided" in token ||
                "not_pending" in token ||
                token == "expired" ||
                token == "not_found"
        }
    }

    /** Steps the viewer through the ready pictures and videos of the same message. */
    private fun viewerStep(delta: Int) {
        val open = local.value.viewer ?: return
        val siblings = references.values.filter { it.messageId == open.messageId }.sortedBy { it.index }
            .map { attachmentItem(it, false) }
            .filter { it.status == AttachmentStatus.READY && it.kind != AttachmentKind.FILE }
        val at = siblings.indexOfFirst { it.key == open.key }
        val next = siblings.getOrNull(at + delta) ?: return
        local.update { it.copy(viewer = next, viewerPosition = viewerPosition(next)) }
    }

    private fun viewerPosition(item: AttachmentItem): ViewerPosition? {
        val siblings = references.values.filter { it.messageId == item.messageId }.sortedBy { it.index }
            .map { attachmentItem(it, false) }
            .filter { it.status == AttachmentStatus.READY && it.kind != AttachmentKind.FILE }
        if (siblings.size < 2) return null
        return ViewerPosition(siblings.indexOfFirst { it.key == item.key } + 1, siblings.size)
    }

    private fun openForward(messageId: String?, index: Int?) {
        val currentTarget = target ?: return
        val row = local.value.rows.firstOrNull { it.id == messageId } as? MessageItem ?: return
        if (!forwardable(row) || session.status.value.phase != ClientPhase.OPEN) return
        forwardJob?.cancel()
        forwarding = Forwarding(currentTarget, row.id, index, null)
        pendingViewerKey = null
        local.update { it.copy(selectedId = null, viewer = null, forward = ForwardSheet()) }
        loadForwardTargets(more = false)
    }

    private fun loadForwardTargets(more: Boolean) {
        val job = forwarding ?: return
        val sheet = local.value.forward ?: return
        if (forwardJob?.isActive == true || (more && (!sheet.hasMore || sheet.sending))) return
        local.update { it.copy(forward = sheet.copy(loading = true, problem = null)) }
        forwardJob = viewModelScope.launch {
            val result = history.forwardTargets(job.target.account, if (more) job.cursor else null)
            if (forwarding?.messageId != job.messageId || target != job.target) return@launch
            val open = local.value.forward ?: return@launch
            when (result) {
                is ClientResult.Ready -> {
                    forwarding = job.copy(cursor = result.value.next)
                    val known = if (more) open.rows else persistentListOf()
                    val ids = known.mapTo(HashSet()) { it.conversation }
                    val fresh = result.value.rows.filter { it.conversation != job.target.conversation && ids.add(it.conversation) }
                    // A bounded window: the chooser keeps at most FORWARD_WINDOW conversations.
                    val rows = (known + fresh.map { ForwardRow(it.conversation, it.title, it.group) }).take(FORWARD_WINDOW)
                    local.update {
                        it.copy(
                            forward = open.copy(
                                rows = rows.toPersistentList(),
                                loading = false,
                                hasMore = result.value.next != null && rows.size < FORWARD_WINDOW
                            )
                        )
                    }
                }
                is ClientResult.Failed -> local.update {
                    it.copy(
                        forward = open.copy(
                            loading = false,
                            problem = failureSentence(
                                result.problem.code, result.problem.statusName, result.problem.check
                            )
                        )
                    )
                }
                is ClientResult.Unavailable -> local.update {
                    it.copy(forward = open.copy(loading = false, problem = uiText(R.string.chat_forward_unavailable)))
                }
            }
        }
    }

    /**
     * Forwarding re-encrypts (media design 6 rule 8): each item is imported if needed, copied into the
     * outbox and prepared again for the new conversation; keys and grants are never reused.
     */
    private fun forwardTo(conversation: String) {
        val job = forwarding ?: return
        val sheet = local.value.forward ?: return
        val destination = sheet.rows.firstOrNull { it.conversation == conversation } ?: return
        if (sheet.sending) return
        val row = window.firstOrNull { it.id == job.messageId } as? MessageItem ?: return
        val items = references.values.filter { it.messageId == job.messageId && (job.index == null || it.index == job.index) }
            .sortedBy { it.index }
        val caption = if (job.index == null) (row.content as? UiText.Data)?.value.orEmpty() else ""
        val generation = session.status.value.generation
        local.update { it.copy(forward = sheet.copy(sending = true, problem = null)) }
        forwardJob?.cancel()
        forwardJob = viewModelScope.launch {
            val account = job.target.account
            val staged = ArrayList<StagedMedia>(items.size)
            var failure: ClientProblem? = null
            for (item in items) {
                val held = media.localFile(account, item) ?: (media.download(account, item) as? TransferState.Ready)?.file
                val copy = held?.let {
                    media.copyToOutbox(account, it, item.fileName.ifEmpty { "file" }, item.declaredMime.ifEmpty { OCTET })
                }
                if (copy == null) {
                    failure = ClientProblem(ClientFailureKind.FAILED, 16, ClientOutcome.NONE)
                    break
                }
                staged += if (item.voiceNote) {
                    copy.copy(
                        width = null,
                        height = null,
                        durationMs = item.durationMs,
                        animated = null,
                        thumbnail = null,
                        voiceNote = true,
                        waveform = VoiceNoteSpec.sanitizeWireWaveform(item.waveform)
                    )
                } else {
                    copy
                }
            }
            val operation = UUID.randomUUID().toString()
            val sent = when {
                failure != null -> ClientResult.Failed(failure)
                staged.isEmpty() -> history.send(account, conversation, caption, operation)
                else -> queue.upload(account, MediaDestination(conversation, destination.group), caption, staged, operation)
            }
            if (sent !is ClientResult.Ready || sent.value.pending) staged.forEach { it.file.delete() }
            val stale = forwarding?.messageId != job.messageId || target != job.target
            if (stale || generation != session.status.value.generation) return@launch
            when (sent) {
                is ClientResult.Ready -> {
                    forwarding = null
                    local.update { it.copy(forward = null, deliveryNotice = uiText(R.string.chat_forward_sent)) }
                }
                is ClientResult.Failed -> local.update { state ->
                    state.copy(forward = state.forward?.copy(sending = false, problem = sendFailure(sent.problem)))
                }
                is ClientResult.Unavailable -> local.update { state ->
                    state.copy(forward = state.forward?.copy(sending = false, problem = uiText(R.string.chat_forward_unavailable)))
                }
            }
        }
    }

    private fun closeForward() {
        // A re-send that the SDK may already have admitted is not cancelled; only the chooser closes.
        if (local.value.forward?.sending != true) forwardJob?.cancel()
        forwarding = null
        local.update { it.copy(forward = null) }
    }

    private data class ResolvedPeerAgentFacts(
        val agent: AgentSummary? = null,
        val fallbackName: String? = null,
        val ai: Boolean = false,
        val voiceCallCapable: Boolean = false
    )

    /**
     * Bridges a direct peer's identifiers across `facts.peer` / `facts.peerPrincipalId` (`principal-*` or
     * `root_commitment`), `contact.list` (`principal_id` <-> `root_commitment`), `identity.directory`
     * (`id` / `principal_id` <-> `contact_identity_commitment`), and `agent.list` / `agent.get`
     * (`AgentSummary.anchor` == `root_commitment`), unioning `ai` and `voiceCallCapable` regardless of
     * which directory holds the bridge on a paired secondary device.
     */
    private suspend fun resolvePeerAgentFacts(
        account: String,
        facts: ConversationHeader?,
        preloadedContacts: List<ContactSummary>? = null
    ): ResolvedPeerAgentFacts {
        val candidateKeys = LinkedHashSet<String>()
        fun addKeyAliases(raw: String?) {
            val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return
            candidateKeys.add(trimmed)
            val bare = trimmed.removePrefix("principal-")
            if (bare.isNotEmpty()) {
                candidateKeys.add(bare)
                candidateKeys.add("principal-$bare")
            }
        }
        addKeyAliases(facts?.peer)
        addKeyAliases(facts?.peerPrincipalId)
        if (candidateKeys.isEmpty()) return ResolvedPeerAgentFacts()

        val (contactRows, identityRows) = coroutineScope {
            val contactsDeferred = async {
                preloadedContacts ?: if (contacts !== UnavailableContactDirectory) {
                    (contacts.contacts(account) as? ClientResult.Ready)?.value.orEmpty()
                } else {
                    emptyList()
                }
            }
            val identitiesDeferred = async {
                if (identities !== UnavailableIdentityDirectory) {
                    readIdentityPages(account)
                } else {
                    emptyList()
                }
            }
            contactsDeferred.await() to identitiesDeferred.await()
        }

        var contactAi = false
        var contactVoice = false
        var contactName: String? = null
        var identityAi = false
        var identityVoice = false
        var identityName: String? = null

        repeat(2) {
            for (row in contactRows) {
                val matches = row.principal in candidateKeys ||
                    row.principal.removePrefix("principal-") in candidateKeys ||
                    (row.root != null && row.root in candidateKeys)
                if (matches) {
                    addKeyAliases(row.principal)
                    addKeyAliases(row.root)
                    if (row.ai) contactAi = true
                    if (row.voiceCallCapable) contactVoice = true
                    if (contactName == null && !row.name.isNullOrBlank()) contactName = row.name
                }
            }
            for (row in identityRows) {
                val principal = row.principal
                val matches = row.id in candidateKeys ||
                    row.id.removePrefix("principal-") in candidateKeys ||
                    (principal != null && (principal in candidateKeys || principal.removePrefix("principal-") in candidateKeys)) ||
                    (row.root != null && row.root in candidateKeys)
                if (matches) {
                    addKeyAliases(row.id)
                    addKeyAliases(row.principal)
                    addKeyAliases(row.root)
                    if (row.ai) identityAi = true
                    if (row.voiceCallCapable) identityVoice = true
                    if (identityName == null && !row.name.isNullOrBlank()) identityName = row.name
                }
            }
        }

        val hostedAgent = findHostedAgentByKeys(account, candidateKeys)
        val agentVoice = hostedAgent != null &&
            hostedAgent.voiceCallCapable &&
            hostedAgent.lifecycle != AgentLifecycle.RETIRED
        return ResolvedPeerAgentFacts(
            agent = hostedAgent,
            fallbackName = contactName ?: hostedAgent?.persona?.name ?: identityName,
            ai = hostedAgent != null || contactAi || identityAi,
            voiceCallCapable = agentVoice || contactVoice || identityVoice
        )
    }

    private suspend fun readIdentityPages(account: String): List<IdentitySummary> {
        val out = ArrayList<IdentitySummary>()
        var cursor: String? = null
        val seen = HashSet<String>()
        repeat(4) {
            val page = (identities.page(account, cursor) as? ClientResult.Ready)?.value ?: return out
            out.addAll(page.rows)
            val next = page.nextCursor?.takeIf { it.isNotEmpty() && seen.add(it) } ?: return out
            cursor = next
        }
        return out
    }

    private suspend fun findHostedAgentByKeys(account: String, candidateKeys: Set<String>): AgentSummary? {
        if (agents === UnavailableAgentDirectory || candidateKeys.isEmpty()) return null
        val orderedAnchors = LinkedHashSet<String>()
        for (key in candidateKeys) {
            if (!key.startsWith("principal-")) orderedAnchors.add(key)
        }
        for (key in candidateKeys) {
            val bare = key.removePrefix("principal-")
            if (bare.isNotEmpty()) orderedAnchors.add(bare)
        }
        for (anchor in orderedAnchors) {
            (agents.agent(account, anchor) as? ClientResult.Ready)?.value?.let { return it }
        }
        var cursor: String? = null
        val seen = HashSet<String>()
        repeat(8) {
            val page = (agents.agentPage(account, cursor) as? ClientResult.Ready)?.value?.page ?: return null
            page.rows.firstOrNull { row ->
                row.anchor in candidateKeys || ("principal-" + row.anchor) in candidateKeys
            }?.let { return it }
            val next = page.next?.takeIf { it.isNotEmpty() && seen.add(it) } ?: return null
            cursor = next
        }
        return null
    }

    private suspend fun current(expected: Long, generation: Long, expectedTarget: Target) {
        currentCoroutineContext().ensureActive()
        if (expected != ticket || generation != session.status.value.generation ||
            !session.status.value.isLive() || target != expectedTarget
        ) {
            throw CancellationException("retired chat")
        }
    }
}

private data class LocalTimelineEntry(
    val item: MessageItem,
    val sec: Long,
    val ms: Long?,
    val anchorId: String?,
    val order: Int
)

private val LOCAL_TIMELINE_ORDER: Comparator<LocalTimelineEntry> =
    compareBy<LocalTimelineEntry>({ it.sec }, { it.ms ?: Long.MAX_VALUE }, { it.order })

private data class Outgoing(
    val operation: String,
    val text: String,
    val sentAt: Long,
    var delivery: LocalDelivery,
    var definite: Boolean = false,
    val staged: List<StagedMedia> = emptyList(),
    /** Refused until a changed identity is reviewed; never resent by itself. */
    var blocked: Boolean = false,
    /** Own server row ids already present in the window when this send was created. */
    val baselineOwnIds: Set<String> = emptySet(),
    /** Creation time in epoch milliseconds for sub-second chronological placement relative to confirmed rows. */
    val sentAtMs: Long? = null,
    /** Last confirmed row id already in [window] when this send was created (guards against peer clock skew). */
    val anchorId: String? = null
) {
    /** The person paused the upload (kept in the sealed outbox entry). */
    var paused: Boolean = false

    /** The last upload fraction shown. */
    var fraction: Float? = null

    /** Cancelled before it was sent; a retry prepares again under a new operation id. */
    var cancelled: Boolean = false

    /** The stable refusal code of the last failure. */
    var reason: String? = null

    /** An expired prepare was already prepared again once. */
    var expiredRetried: Boolean = false

    /** The SDK prepares in item order, once all were begun. */
    var prepares: List<String> = emptyList()

    /** The exact request of this media send, recorded with [prepares]. */
    var body: String? = null

    /** The staged items as stored, kept for a send whose files are gone. */
    var media: List<QueuedMedia> = emptyList()

    /** The person confirmed "Delete for everyone"; the entry is handed to the application queue. */
    var deleting: Boolean = false

    /** Stopped by this device without proof that it never left: "Sending stopped.", no Retry. */
    var stopped: Boolean = false

    /** The new-key decision runs for this entry now. */
    var deciding: Boolean = false

    /** Some try of this key ended without a definite answer; a retry keeps the key. */
    var uncertain: Boolean = false

    /** Waits so far for another run of the same key (`OperationReconciliationRequired`). */
    var busyWaits: Int = 0

    /** The id the send's own answer carried, for a delete confirmed just after it was admitted. */
    var messageId: String? = null

    /** The generation of each of [prepares], stored with them. */
    var generations: List<Long> = emptyList()

    /** The cancel could not be stored: the stop holds in this process only, the staged files are gone, no "Send again". */
    var markFailed: Boolean = false

    /** Staged files of a send whose request may have left are gone: it is never sent again, only deleted for everyone. */
    var mediaLost: Boolean = false

    /** Its prepares or its request were stored at its commit point, so its `conversation.send` may have been issued. */
    val issued: Boolean get() = prepares.isNotEmpty() || body != null

    fun queuedMedia(): List<QueuedMedia> = if (staged.isEmpty()) {
        media
    } else {
        staged.map {
            QueuedMedia(
                path = it.file.path,
                fileName = it.fileName,
                mime = it.mime,
                width = it.width,
                height = it.height,
                durationMs = it.durationMs,
                animated = it.animated,
                thumbnail = it.thumbnail,
                size = it.size,
                voiceNote = it.voiceNote,
                waveform = it.waveform
            )
        }
    }

    /** `authority_unavailable` refusals in a row. */
    var authorityRefusals: Int = 0

    /** Automatic online retry attempts consumed for transient text send failures. */
    var onlineRetries: Int = 0

    /** Correlation id returned by an async `conversation.send` `pending` reply, when provided. */
    var clientMessageId: String? = null

    /** True once a terminal `conversation.send.changed` event has settled this send attempt. */
    var asyncSettled: Boolean = false

    /** True once delivery is confirmed and this row stays only until the next `merge()` ingests the server row. */
    var delivered: Boolean = false

    /** The read ticket active when [delivered] became true; any newer page merge may prune this row. */
    var deliveredAtTicket: Long = 0L

    override fun toString() = "Outgoing(<redacted>)"
}

/** Statuses during which a streaming viewer stays open. */
private val STREAMING = setOf(AttachmentStatus.LOADING, AttachmentStatus.PAUSED)
private val TERMINAL_PENDING_VIEWER_STATUS = setOf(
    AttachmentStatus.FAILED,
    AttachmentStatus.EXPIRED,
    AttachmentStatus.REVOKED,
    AttachmentStatus.NOT_ON_DEVICE
)
private const val UPLOAD_PREFIX = "upload:"

/** Send refusals that mean "waiting for a connection": the send waits in the queue and goes on reconnect. */
private val MEDIA_WAITING =
    setOf("stream_closed", "not_ready", "authority_unavailable", "locked", "shutdown_draining", "app_locked", "account_unavailable")

/** Waits for another run of the same key, about five minutes in all; then "Not sent" with Retry under the same key. */
private val RECONCILE_WAITS_MS = listOf(2_000L, 4_000L, 8_000L, 16_000L, 30_000L, 60_000L, 60_000L, 60_000L, 60_000L)

/** The wait before a media send refused with `authority_unavailable` while connected is tried once more. */
private const val AUTHORITY_RETRY_MS = 3_000L

/** The box of a staged item from the metadata measured on this device, so the row does not jump when it is sent. */
private fun stagedAspect(staged: StagedMedia): Float {
    val width = staged.width ?: return MediaAttachment.DEFAULT_RATIO
    val height = staged.height ?: return MediaAttachment.DEFAULT_RATIO
    if (width <= 0 || height <= 0) return MediaAttachment.DEFAULT_RATIO
    return (width.toFloat() / height).coerceIn(MediaAttachment.MIN_RATIO, MediaAttachment.MAX_RATIO)
}

/** The commit point stored nothing: no request went; Retry keeps the key. */
private val NOT_STORED = ClientProblem(ClientFailureKind.STORAGE, 8, ClientOutcome.NONE)

/** The commit point found the entry blocked by a review: nothing went, and the block stands. */
private val REVIEW_PENDING =
    ClientProblem(ClientFailureKind.FAILED, 4, ClientOutcome.REFUSED, statusName = SendBlock.IDENTITY_CHANGE_PENDING)

/** The commit point found the entry cancelled or deleting: nothing went. */
private val STOPPED = ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.NONE, statusName = MediaTransfers.STOPPED_HERE)

/** Status names of failures that mean "no live session"; such sends wait in the queue. */
private val OFFLINE = setOf("unavailable", "offline", "closed")

/** Status/check names for transient text send failures eligible for bounded online backoff retry. */
private val TRANSIENT_TEXT_RETRY = setOf(
    "busy",
    "account_busy",
    "account_command_backpressure",
    "unavailable",
    "offline",
    "closed",
    "timeout"
)

/** Deterministic send refusals that must immediately settle to failed and never enter automatic online retry. */
private val DETERMINISTIC_SEND_REFUSAL_TOKENS = setOf(
    "contactrequestpending",
    "reachclosed",
    "recipientblocked",
    "conversationabsent",
    "peerupgraderequired",
    "notacontact"
)

internal fun isDeterministicSendRefusal(problem: ClientProblem): Boolean {
    return listOfNotNull(problem.statusName, problem.check).any { token ->
        token.trim().lowercase(java.util.Locale.ROOT).replace("_", "") in DETERMINISTIC_SEND_REFUSAL_TOKENS
    }
}

/** Bounded automatic online retry schedule (2s, 5s, 10s) before settling a transient text failure. */
private val ONLINE_RETRY_DELAYS_MS = listOf(2_000L, 5_000L, 10_000L)

/** Bounded retry schedule (250ms, 600ms, 1200ms) when `message.receipt.read` hits transient `account_command_backpressure`. */
private val MARK_READ_BACKPRESSURE_DELAYS_MS = listOf(250L, 600L, 1_200L)

/** Bounded status reconciliation delays (ms) for async `pending` sends in case `conversation.send.changed` is missed. */
private val ASYNC_STATUS_POLL_DELAYS_MS = listOf(0L, 120L, 400L, 1_200L, 3_000L, 7_000L, 12_000L, 25_000L)

/** Clock skew tolerance (seconds) when reconciling a local text outbox entry against server history. */
private const val RECONCILE_CLOCK_SKEW_SECS = 30L
private const val LOCAL_PREFIX = "local:"
private const val PERMISSION_DENIED_CODE = 12
private const val AUTHORIZATION_REJECTED = "authorization_rejected"

private fun TimelineItem.isIncomingReadable(): Boolean = when (this) {
    is MessageItem -> !own && !deleted
    is CallItem -> !own
    is CardItem -> false
    is TaskItem -> false
}

private fun shouldFallbackCallRead(problem: ClientProblem): Boolean = problem.code == PERMISSION_DENIED_CODE ||
    problem.kind == ClientFailureKind.AUTHORIZATION ||
    problem.outcome == ClientOutcome.UNKNOWN ||
    problem.check == AUTHORIZATION_REJECTED ||
    problem.statusName == AUTHORIZATION_REJECTED

/** Ids of the local identity and encryption service lines; they are never message ids. */
internal const val IDENTITY_LINE = "identity-line:"

private fun keyOf(attachment: MediaAttachment) = attachment.messageId + "/" + attachment.index

private fun kindOf(mime: String, fileName: String = "") = when (MediaAttachment.kindOf(mime, fileName)) {
    MediaKind.IMAGE -> AttachmentKind.IMAGE
    MediaKind.ANIMATED -> AttachmentKind.ANIMATED
    MediaKind.VIDEO -> AttachmentKind.VIDEO
    MediaKind.FILE -> AttachmentKind.FILE
}
private fun List<QueuedMedia>.toPresentStagedMedia(): List<StagedMedia> = mapNotNull { item ->
    val file = File(item.path)
    if (!file.isFile || file.length() <= 0L) {
        null
    } else {
        StagedMedia(
            file = file,
            fileName = item.fileName,
            mime = item.mime,
            width = item.width,
            height = item.height,
            durationMs = item.durationMs,
            animated = item.animated,
            thumbnail = item.thumbnail,
            voiceNote = item.voiceNote,
            waveform = item.waveform
        )
    }
}

private const val OUTBOX_LIMIT = 64
private const val SETTLED_SEND_LIMIT = 128
private const val CARD_PAGES = 4
private const val CARD_WINDOW = 200

/** At most one "input not applied" notice per card in this interval. */
private const val INPUT_NOTICE_INTERVAL_NANOS = 5_000_000_000L

private fun localQueue(media: MediaRepository, session: ClientSessionRepository) =
    MediaTransfers(media, session, CoroutineScope(SupervisorJob() + Dispatchers.Main))
private const val GALLERY_WINDOW = 2_000
private const val GALLERY_BATCH = 30
private const val GALLERY_PAGES_PER_LOAD = 5

/** Send refusals in the person's words; null leaves the generic sentence. [peer] names the other person when known. */
private fun mediaFailure(problem: ClientProblem, maxDevices: Int, peer: UiText?): UiText? {
    val raw = MediaRefusals.code(problem) ?: return null
    return when (raw.trim().lowercase(java.util.Locale.ROOT)) {
        AUTHORITY_UNAVAILABLE -> uiText(R.string.chat_send_needs_card)
        "recipient_limit", "recipientlimit" -> uiText(R.string.chat_media_recipient_limit_count, UiText.Number(maxDevices.toLong()))
        "peer_upgrade_required", "peerupgraderequired" ->
            peer?.let { uiText(R.string.chat_media_peer_upgrade_named, it) } ?: uiText(R.string.chat_media_peer_upgrade)
        "file_too_large", "filetoolarge" -> uiText(R.string.chat_media_file_too_large)
        "manifest_too_large", "manifesttoolarge" -> uiText(R.string.chat_media_manifest_too_large)
        "quota_exceeded", "quotaexceeded" -> uiText(R.string.chat_media_quota_exceeded)
        "disk_full", "diskfull" -> uiText(R.string.chat_media_disk_full)
        "expired" -> uiText(R.string.chat_media_expired)
        "large_attachments", "largeattachments" -> uiText(R.string.chat_media_not_enabled)
        "integrity_failed", "integrityfailed" -> uiText(R.string.chat_media_integrity_failed)
        else -> org.ramflux.designsystem.failureWords(raw)
    }
}

/** Download refusals in the person's words; the state's own text covers the rest. */
private fun downloadFailure(code: String): UiText? = when (code) {
    "disk_full" -> uiText(R.string.chat_media_disk_full)
    "integrity_failed" -> uiText(R.string.chat_media_integrity_failed)
    "large_attachments" -> uiText(R.string.chat_media_not_enabled)
    "authority_unavailable", "stream_closed", "not_ready" -> uiText(R.string.chat_media_waiting_connection)
    else -> null
}

private fun refusalText(refusals: Set<StageRefusal>): UiText = when {
    StageRefusal.METADATA_NOT_REMOVED in refusals -> uiText(R.string.chat_media_metadata_not_removed)
    StageRefusal.VIDEO_TOO_LONG in refusals -> uiText(R.string.chat_media_video_too_long)
    StageRefusal.VIDEO_TOO_LARGE in refusals -> uiText(R.string.chat_media_video_too_large)
    else -> uiText(R.string.chat_media_not_staged)
}
private const val FORWARD_WINDOW = 500
private const val OCTET = "application/octet-stream"

/** A message can be forwarded when the SDK accepted it and it still has text or attachments. */
internal fun forwardable(row: MessageItem) = row.delivery == null && !row.deleted && !row.placeholder && !row.service &&
    (row.attachments.isNotEmpty() || (row.content as? UiText.Data)?.value?.isNotBlank() == true) &&
    row.attachments.none { it.status in UNFORWARDABLE }

private val UNFORWARDABLE = setOf(AttachmentStatus.REVOKED, AttachmentStatus.EXPIRED, AttachmentStatus.NOT_ON_DEVICE)
private const val WINDOW = 1_000
private const val DRAFT_DEBOUNCE_MS = 400L

/** The outbox of a host without sealed storage: in memory, for this view model only; nothing outlives the process. */
private class MemoryChatOutbox : ChatOutboxRepository {
    private val sends = HashMap<String, List<QueuedSend>>()
    override suspend fun load(account: String, conversation: String): List<QueuedSend> =
        synchronized(sends) { sends["$account/$conversation"].orEmpty() }
    override suspend fun save(account: String, conversation: String, sends: List<QueuedSend>): ClientResult<Unit> {
        synchronized(this.sends) {
            if (sends.isEmpty()) this.sends.remove("$account/$conversation") else this.sends["$account/$conversation"] = sends
        }
        return ClientResult.Ready(Unit)
    }
    override suspend fun clearAccount(account: String) {
        synchronized(sends) { sends.keys.removeAll { it.startsWith("$account/") } }
    }
}

private object NoChatDrafts : ChatDraftRepository {
    override suspend fun load(account: String, conversation: String): String? = null
    override suspend fun save(account: String, conversation: String, text: String): ClientResult<Unit> = ClientResult.Ready(Unit)
    override suspend fun clear(account: String, conversation: String) = Unit
    override suspend fun clearAccount(account: String) = Unit
}

private fun receiptLabel(receipts: List<MessageReceipt>): Receipt? {
    val state = receipts.maxByOrNull { rank(it.state) }?.state ?: return null
    return when (state) {
        "read" -> Receipt.READ
        "delivered" -> Receipt.DELIVERED
        "sent" -> Receipt.SENT
        else -> null
    }
}

private fun rank(state: String) = when (state) {
    "read" -> 3
    "delivered" -> 2
    "sent" -> 1
    else -> 0
}

private fun sendFailure(problem: ClientProblem): UiText = when (problem.outcome) {
    ClientOutcome.UNKNOWN -> uiText(R.string.ui_send_outcome_is_unknown_refresh_before_making_another)
    ClientOutcome.NONE, ClientOutcome.REFUSED -> failureSentence(
        problem.code,
        problem.statusName,
        problem.check
    )
}

private fun actionFailure(problem: ClientProblem): UiText = when (problem.outcome) {
    ClientOutcome.UNKNOWN -> uiText(R.string.ui_send_outcome_is_unknown_refresh_before_making_another)
    ClientOutcome.NONE, ClientOutcome.REFUSED -> failureSentence(
        problem.code,
        problem.statusName,
        problem.check
    )
}

private fun failedNotice(problem: ClientProblem): UiText? = when {
    problem.outcome == ClientOutcome.UNKNOWN -> null
    problem.statusName == AUTHORITY_UNAVAILABLE -> uiText(R.string.chat_send_needs_card)
    else -> uiText(R.string.ui_delivery_failed)
}

private const val AUTHORITY_UNAVAILABLE = "authority_unavailable"
private const val UNSUPPORTED_FOR_GROUP = "unsupported_for_group"
private const val TYPING_REFRESH_MS = 4_000L
private const val AGENT_PROGRESS_TTL_MS = 30_000L
private const val POST_APPROVAL_WRAPPER_GRACE_MS = 15_000L
private const val WATCH_RETRY_INITIAL_MS = 250L
private const val WATCH_RETRY_MAX_MS = 30_000L
private const val TASK_PREFIX = "task:"
private const val STANDALONE_APPROVAL_PREFIX = "approval:"
private const val EPOCH_MILLIS_THRESHOLD = 100_000_000_000L
private const val TASK_PAGES = 4
private const val PERMISSION_PAGES = 4
private val TERMINAL_TASK_STATES = setOf("done", "completed", "failed", "cancelled", "canceled")
private val STALE_APPROVAL_CODES = setOf("approval_expired", "approval_not_found", "approval_already_decided", "task_not_found")
private val TASK_WATCH_TOPICS = setOf(
    TaskTopic.TASKS,
    TaskTopic.APPROVAL_REQUESTED,
    TaskTopic.APPROVAL_GRANTED,
    TaskTopic.APPROVAL_DENIED
)

private fun UnavailableReason.description(): UiText = when (this) {
    UnavailableReason.FEATURE_NOT_INSTALLED -> uiText(R.string.ui_the_feature_is_not_installed)
    UnavailableReason.UNSUPPORTED_BY_CORE -> uiText(R.string.ui_the_sdk_operation_is_not_available_in_this)
    UnavailableReason.CUSTODY_PROVIDER_REQUIRED -> uiText(R.string.ui_secure_account_access_is_required_on_this_device)
}

/** The wording of a group service row from its action; the row itself carries no text. */
private fun serviceLine(action: String?): Int = when (action) {
    "member_added" -> R.string.chat_service_member_added
    "member_removed" -> R.string.chat_service_member_removed
    "name_changed" -> R.string.chat_service_name_changed
    "key_changed" -> R.string.chat_service_key_changed
    "pin_added" -> R.string.chat_service_pin_added
    "pin_removed" -> R.string.chat_service_pin_removed
    else -> R.string.ui_service_message
}

/** Message actions an MLS group chat does not offer in this build (batch GROUP-MLS-UI). */
private fun groupUnavailable(action: ChatAction) = when (action) {
    ChatAction.Reply, ChatAction.Edit, ChatAction.DeleteForMe, ChatAction.DeleteForEveryone, is ChatAction.React,
    is ChatAction.Forward, is ChatAction.Pick, is ChatAction.Picked, ChatAction.PreviewSend -> true
    else -> false
}
