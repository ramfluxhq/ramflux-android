// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.conversations
import androidx.annotation.VisibleForTesting
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.collections.immutable.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import org.ramflux.data.*
import org.ramflux.designsystem.UiText
import org.ramflux.designsystem.UntrustedKind
import org.ramflux.designsystem.failureSentence
import org.ramflux.designsystem.uiText
import org.ramflux.feature.conversations.impl.R

@HiltViewModel
class ConversationsViewModel private constructor(
    private val directory: ConversationDirectoryRepository,
    private val accounts: AccountAccessRepository,
    private val session: ClientSessionRepository,
    private val identity: ContactIdentityRepository,
    private val avatars: AvatarRepository,
    private val mlsGroups: MlsGroupSession?,
    @Suppress("UNUSED_PARAMETER") marker: Unit
) : ViewModel() {
    @Inject constructor(
        directory: ConversationDirectoryRepository,
        accounts: AccountAccessRepository,
        session: ClientSessionRepository,
        identity: ContactIdentityRepository,
        avatars: AvatarRepository,
        mlsGroups: MlsGroupSession
    ) : this(directory, accounts, session, identity, avatars, mlsGroups, Unit)

    constructor(
        directory: ConversationDirectoryRepository,
        accounts: AccountAccessRepository,
        session: ClientSessionRepository,
        identity: ContactIdentityRepository = UnavailableContactIdentity,
        avatars: AvatarRepository = NoOpAvatarRepository
    ) : this(directory, accounts, session, identity, avatars, null, Unit)
    private val local = MutableStateFlow(ConversationsState())
    private val directoryMlsRevision = MutableStateFlow(0L)
    private val channel = Channel<ConversationsEvent>(Channel.BUFFERED)
    val events = channel.receiveAsFlow()

    @OptIn(ExperimentalCoroutinesApi::class)
    private val mlsSnapshots: Flow<Map<String, MlsGroupLiveState>> =
        local.map { it.accountId }.distinctUntilChanged().flatMapLatest { accountId ->
            if (accountId == null || mlsGroups == null) flowOf(emptyMap()) else mlsGroups.liveStates(accountId)
        }

    val state = combine(local, session.status, mlsSnapshots, directoryMlsRevision) { value, status, snapshots, baseRev ->
        if (status.phase != ClientPhase.OPEN) {
            ConversationsState(problem = uiText(R.string.ui_private_data_is_closed))
        } else {
            overlayMlsGroups(value, snapshots, baseRev)
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000, replayExpirationMillis = 0), ConversationsState())
    private var request: Job? = null
    private var reopening: Job? = null
    private var opening: Job? = null
    private var avatarJob: Job? = null
    private var cursor: String? = null
    private var ticket = 0L

    /** Merging, sorting and row projection run here, never on the main thread. */
    @VisibleForTesting var work: CoroutineDispatcher = Dispatchers.Default
    private val window = ConversationWindow()
    private val windowLock = Mutex()
    private var visible = false
    private var watch: Job? = null
    private var watchedAccount: String? = null
    private var needsResumeRefresh = false
    private var needsTrailingReload = false
    private val lifecycle = viewModelScope.launch {
        session.status.map { it.phase to it.generation }.distinctUntilChanged().collect { (phase, _) ->
            request?.cancel()
            avatarJob?.cancel()
            stopWatch()
            ticket++
            cursor = null
            needsResumeRefresh = false
            needsTrailingReload = false
            directoryMlsRevision.value = 0L
            windowLock.withLock { window.clear() }
            local.value = ConversationsState()
            if (phase == ClientPhase.OPEN && session.status.value.isLive()) read(more = false, userRefresh = false)
        }
    }
    private val suspendWatch = viewModelScope.launch {
        var wasPausedWhileOpen = false
        session.status.map { it.phase to it.isLive() }.distinctUntilChanged().collect { (phase, live) ->
            if (!live) {
                needsResumeRefresh = true
                if (phase == ClientPhase.OPEN) {
                    request?.cancel()
                    avatarJob?.cancel()
                    stopWatch()
                    wasPausedWhileOpen = true
                } else {
                    wasPausedWhileOpen = false
                }
            } else if (wasPausedWhileOpen) {
                wasPausedWhileOpen = false
                if (visible) {
                    needsResumeRefresh = false
                    if (request?.isActive != true) {
                        read(more = false, userRefresh = false)
                    }
                } else {
                    needsResumeRefresh = true
                }
            }
        }
    }
    private val accountWatch = viewModelScope.launch {
        val initialRevision = (accounts.revisions as? SharedFlow<Int>)?.replayCache?.lastOrNull()
        var skippedInitial = false
        accounts.revisions.collect { revision ->
            if (!skippedInitial && initialRevision != null && revision == initialRevision) {
                skippedInitial = true
                return@collect
            }
            skippedInitial = true
            if (!session.status.value.isLive()) return@collect
            request?.cancel()
            avatarJob?.cancel()
            stopWatch()
            cursor = null
            needsTrailingReload = false
            directoryMlsRevision.value = 0L
            windowLock.withLock { window.clear() }
            read(more = false, userRefresh = false)
        }
    }
    fun onAction(action: ConversationsAction) {
        when (action) {
            ConversationsAction.Back, ConversationsAction.SetupAccount -> {
                request?.cancel()
                ticket++
                local.update { it.copy(loading = false, refreshing = false, loadingMore = false, opening = false) }
                viewModelScope.launch {
                    channel.send(if (action == ConversationsAction.Back) ConversationsEvent.Back else ConversationsEvent.SetupAccount)
                }
            }
            ConversationsAction.Refresh -> {
                val status = session.status.value
                if (status.phase != ClientPhase.OPEN) {
                    if (status.phase != ClientPhase.OPENING && reopening?.isActive != true) {
                        reopening = viewModelScope.launch { session.foreground() }
                    }
                } else if (!status.isLive()) {
                    needsResumeRefresh = true
                } else if (request?.isActive != true) {
                    read(more = false, userRefresh = true)
                }
            }
            ConversationsAction.Resume -> {
                if (!session.status.value.isLive()) {
                    needsResumeRefresh = true
                } else if (
                    request?.isActive != true &&
                    (!local.value.loaded || local.value.problem != null || watch?.isActive != true || needsResumeRefresh)
                ) {
                    // Skip redundant full-page reload when the live event subscription is already synced and not returning from suspension.
                    needsResumeRefresh = false
                    read(more = false, userRefresh = false)
                }
            }
            ConversationsAction.LoadMore -> if (request?.isActive != true && cursor != null) read(more = true, userRefresh = false)
            ConversationsAction.Compose -> viewModelScope.launch { channel.send(ConversationsEvent.Compose) }
            ConversationsAction.OpenRequests -> viewModelScope.launch { channel.send(ConversationsEvent.Requests) }
            is ConversationsAction.Visible -> {
                val wasVisible = visible
                visible = action.visible
                if (visible) {
                    if (session.status.value.isLive()) {
                        local.value.accountId?.takeIf { local.value.loaded }?.let(::startWatch)
                        if (needsResumeRefresh && request?.isActive != true) {
                            needsResumeRefresh = false
                            read(more = false, userRefresh = false)
                        }
                    }
                } else {
                    if (wasVisible || local.value.loaded || watch != null) {
                        needsResumeRefresh = true
                    }
                    stopWatch()
                }
            }
            // A list refresh still running is retired by opening a row; only another open in flight blocks a tap.
            is ConversationsAction.Open -> if (opening?.isActive != true && local.value.rows.any { it.id == action.id }) open(action.id)
        }
    }

    /** Account absence is asserted only by a successful authoritative catalog. */
    private suspend fun account(expected: Long, generation: Long, requiredId: String? = null): AccountSummary? {
        val result = accounts.list()
        current(expected, generation)
        when (result) {
            is ClientResult.Failed -> {
                cursor = null
                local.value = result.notice(ConversationsState(), uiText(R.string.ui_account_state))
                return null
            }
            is ClientResult.Unavailable -> {
                cursor = null
                local.value = result.notice(ConversationsState(), uiText(R.string.ui_account_state))
                return null
            }
            is ClientResult.Ready -> {
                val active = result.value.accounts.find { it.id == result.value.activeId && it.unlocked }
                if (active == null) {
                    cursor = null
                    local.value = ConversationsState(accountRequired = true)
                    return null
                }
                if (requiredId != null && active.id != requiredId) {
                    cursor = null
                    local.value = ConversationsState(problem = uiText(R.string.ui_the_active_account_changed_refresh_the_list))
                    return null
                }
                return active
            }
        }
    }
    private fun read(more: Boolean, userRefresh: Boolean = false) {
        if (!session.status.value.isLive()) return
        val expected = ++ticket
        val generation = session.status.value.generation
        val previous = local.value
        if (!more) {
            cursor = null
            needsTrailingReload = false
            // A loaded list stays on screen while it reloads (resume, resync); the first load shows the skeleton.
            local.value = if (previous.loaded) {
                previous.copy(
                    loading = !userRefresh,
                    refreshing = userRefresh,
                    loadingMore = false,
                    problem = null,
                    problemKind = null,
                    unavailable = null,
                    unavailableReason = null
                )
            } else {
                ConversationsState(loading = true)
            }
        } else {
            local.update {
                it.copy(
                    loading = false,
                    refreshing = false,
                    loadingMore = true,
                    problem = null,
                    problemKind = null,
                    unavailable = null,
                    unavailableReason = null
                )
            }
        }
        request = viewModelScope.launch {
            try {
                val selected = account(expected, generation, if (more) previous.accountId else null) ?: return@launch
                local.update { it.copy(accountId = selected.id, accountLabel = selected.label ?: selected.id) }
                val mlsRevAtRead = if (!more) mlsGroups?.revision(selected.id) ?: 0L else directoryMlsRevision.value
                val result = directory.page(selected.id, if (more) cursor else null)
                current(expected, generation)
                account(expected, generation, selected.id) ?: return@launch
                when (result) {
                    is ClientResult.Ready -> {
                        val next = result.value.nextCursor
                        if (result.value.rows.map { it.id }.distinct().size != result.value.rows.size || (next != null && next == cursor)) {
                            local.update { it.copy(problem = uiText(R.string.ui_page_conflict_refresh_the_list), hasMore = false) }
                            cursor = null
                            return@launch
                        }
                        val (rows, added) = withContext(work) {
                            windowLock.withLock {
                                if (!more) window.clear()
                                val kept = window.merge(result.value.rows)
                                project(window.ordered()) to kept
                            }
                        }
                        current(expected, generation)
                        cursor = next
                        val requests = if (more) previous.requests else directory.pendingRequests(selected.id).countOrNull()
                        current(expected, generation)
                        val fresh = ConversationsState(
                            accountId = selected.id, accountLabel = selected.label ?: selected.id,
                            rows = rows, loaded = true, hasMore = cursor != null, autoLoad = added > 0, requests = requests,
                            changedPeers = previous.changedPeers,
                            avatarPaths = previous.avatarPaths,
                            groupAvatarPaths = previous.groupAvatarPaths,
                            unavailable = if (more) previous.unavailable else null,
                            unavailableReason = if (more) previous.unavailableReason else null
                        )
                        if (!more) directoryMlsRevision.value = mlsRevAtRead
                        local.value = fresh
                        loadAvatars(selected.id, rows)
                        if (visible) startWatch(selected.id)
                    }
                    is ClientResult.Failed -> local.update { result.notice(it, uiText(R.string.ui_conversations)) }
                    is ClientResult.Unavailable -> local.update { result.notice(it, uiText(R.string.ui_conversations)) }
                }
            } finally {
                if (expected == ticket) {
                    local.update { it.copy(loading = false, refreshing = false, loadingMore = false) }
                    if (needsTrailingReload && session.status.value.isLive()) {
                        needsTrailingReload = false
                        read(more = false, userRefresh = false)
                    }
                }
            }
        }
    }
    private fun loadAvatars(account: String, rows: List<ConversationItem>) {
        val peers = rows.asSequence().filter { !it.group }.mapNotNull { it.peer }.distinct().toList()
        val groupIds = if (mlsGroups != null) {
            rows.asSequence().filter { it.group }.mapNotNull { it.groupId }.distinct().toList()
        } else {
            emptyList()
        }
        if (peers.isEmpty() && groupIds.isEmpty()) return
        avatarJob?.cancel()
        avatarJob = viewModelScope.launch {
            val loaded = LinkedHashMap<String, String>(local.value.avatarPaths)
            val loadedGroups = LinkedHashMap<String, String>(local.value.groupAvatarPaths)
            val limiter = Semaphore(AVATAR_CONCURRENCY)
            val peerResults = coroutineScope {
                peers.map { peer ->
                    async {
                        limiter.withPermit { peer to avatars.getContact(account, peer, includeBytes = true) }
                    }
                }.awaitAll()
            }
            for ((peer, res) in peerResults) {
                if (res is ClientResult.Ready) {
                    val path = res.value.localPath
                    if (path != null) loaded[peer] = path else loaded.remove(peer)
                }
            }
            val mls = mlsGroups
            if (mls != null && groupIds.isNotEmpty()) {
                val groupResults = coroutineScope {
                    groupIds.map { groupId ->
                        async {
                            limiter.withPermit { groupId to mls.loadAvatar(account, groupId) }
                        }
                    }.awaitAll()
                }
                for ((groupId, res) in groupResults) {
                    if (res is ClientResult.Ready) {
                        val path = res.value.path
                        if (path != null) loadedGroups[groupId] = path else loadedGroups.remove(groupId)
                    }
                }
            }
            if (local.value.accountId == account) {
                local.update {
                    it.copy(
                        avatarPaths = loaded.toPersistentMap(),
                        groupAvatarPaths = loadedGroups.toPersistentMap()
                    )
                }
            }
        }
    }

    private companion object {
        const val AVATAR_CONCURRENCY = 4
        const val EPOCH_MILLIS_THRESHOLD = 100_000_000_000L
        const val MILLIS_PER_SECOND = 1_000L

        fun normalizeEpochSeconds(value: Long): Long =
            if (value > EPOCH_MILLIS_THRESHOLD || value < -EPOCH_MILLIS_THRESHOLD) value / MILLIS_PER_SECOND else value

        fun overlayMlsGroups(state: ConversationsState, snapshots: Map<String, MlsGroupLiveState>, baseRev: Long): ConversationsState {
            if (snapshots.isEmpty() || state.rows.isEmpty()) return state
            var changed = false
            val updated = state.rows.map { item ->
                if (!item.group || item.groupId == null) return@map item
                val snap = snapshots[item.groupId] ?: return@map item
                val snapActivitySec = snap.lastActivityAt?.takeIf { it > 0L }?.let(::normalizeEpochSeconds)?.takeIf { it > 0L }
                val itemActivitySec = (item.timestamp as? UiText.RelativeTime)?.epochSeconds?.takeIf { it > 0L }
                val itemReadSeq = item.readLogSeq
                val itemLastSeq = item.lastLogSeq
                val directoryNewerActivity = snapActivitySec != null && itemActivitySec != null && itemActivitySec > snapActivitySec
                val readAdvanced = !directoryNewerActivity &&
                    itemReadSeq != null &&
                    itemLastSeq != null &&
                    snap.readLogSeq > itemReadSeq &&
                    snap.lastLogSeq >= maxOf(itemLastSeq, snap.readLogSeq)
                val isNewer = snap.revision > baseRev ||
                    readAdvanced ||
                    (snapActivitySec != null && (itemActivitySec == null || snapActivitySec > itemActivitySec))
                if (!isNewer) return@map item
                val unreadCount = snap.unread.coerceAtLeast(0L).toULong()
                val nextUnread = unreadCount.toString()
                val nextHasUnread = unreadCount > 0uL
                val nextMentions = snap.unreadMentions.coerceAtLeast(0L)
                val nextLastLogSeq = maxOf(item.lastLogSeq ?: 0L, snap.lastLogSeq)
                val nextActivitySec = when {
                    snapActivitySec == null -> itemActivitySec
                    itemActivitySec == null -> snapActivitySec
                    else -> maxOf(itemActivitySec, snapActivitySec)
                }
                val nextTimestamp = if (nextActivitySec != null && nextActivitySec != itemActivitySec) {
                    UiText.RelativeTime(nextActivitySec)
                } else {
                    item.timestamp
                }
                val nextMuted = snap.muted ?: item.muted
                if (
                    item.unread == nextUnread &&
                    item.hasUnread == nextHasUnread &&
                    item.unreadMentions == nextMentions &&
                    item.readLogSeq == snap.readLogSeq &&
                    item.lastLogSeq == nextLastLogSeq &&
                    item.timestamp == nextTimestamp &&
                    item.muted == nextMuted
                ) {
                    item
                } else {
                    changed = true
                    item.copy(
                        unread = nextUnread,
                        hasUnread = nextHasUnread,
                        unreadMentions = nextMentions,
                        readLogSeq = snap.readLogSeq,
                        lastLogSeq = nextLastLogSeq,
                        timestamp = nextTimestamp,
                        muted = nextMuted
                    )
                }
            }
            return if (changed) state.copy(rows = updated.toPersistentList()) else state
        }
    }

    private fun open(id: String) {
        if (!session.status.value.isLive()) return
        val accountId = local.value.accountId ?: return
        val expected = ++ticket
        val generation = session.status.value.generation
        request?.cancel()
        local.update { it.copy(opening = true, refreshing = false) }
        request = viewModelScope.launch {
            try {
                account(expected, generation, accountId) ?: return@launch
                val result = directory.openAvailability(accountId, id)
                current(expected, generation)
                account(expected, generation, accountId) ?: return@launch
                when (result) {
                    is ClientResult.Ready -> {
                        val row = local.value.rows.firstOrNull { it.id == id }
                        channel.send(ConversationsEvent.OpenChat(accountId, id, row?.shownTitle ?: id, row?.groupId))
                    }
                    is ClientResult.Unavailable -> local.update { result.notice(it, uiText(R.string.ui_chat)) }
                    is ClientResult.Failed -> local.update { result.notice(it, uiText(R.string.ui_chat)) }
                }
            } finally {
                if (expected == ticket) local.update { it.copy(opening = false) }
            }
        }
        opening = request
    }

    /** One shared subscription per visible list; cancelled when the list leaves the screen. */
    private fun startWatch(account: String) {
        if (watch?.isActive == true && watchedAccount == account) return
        stopWatch()
        watchedAccount = account
        val generation = session.status.value.generation
        watch = viewModelScope.launch {
            // The signals are only collected so the repository learns of changes; the badge reads its changed set.
            launch { identity.changes(account).collect { } }
            launch {
                identity.changed(account).collect { peers ->
                    if (session.status.value.generation == generation && local.value.accountId == account) {
                        local.update { it.copy(changedPeers = peers.toPersistentSet()) }
                    }
                }
            }
            directory.changes(account).collect { result ->
                if (session.status.value.generation != generation || local.value.accountId != account) return@collect
                val change = (result as? ClientResult.Ready)?.value ?: return@collect
                apply(account, change)
            }
        }
    }

    private fun stopWatch() {
        watch?.cancel()
        watch = null
        watchedAccount = null
    }

    private suspend fun apply(account: String, change: ConversationChange) {
        when (change) {
            ConversationChange.Reload -> if (request?.isActive == true) {
                needsTrailingReload = true
            } else {
                read(more = false, userRefresh = false)
            }
            ConversationChange.Requests -> {
                val count = directory.pendingRequests(account).countOrNull()
                if (local.value.accountId == account) local.update { it.copy(requests = count) }
            }
            is ConversationChange.Upsert, is ConversationChange.Remove -> {
                // Queue a trailing reload if a page read is currently in flight so events arriving mid-read are not lost.
                if (request?.isActive == true) {
                    needsTrailingReload = true
                    return
                }
                val rows = withContext(work) {
                    windowLock.withLock {
                        if (change is ConversationChange.Upsert) window.upsert(change.row, change.titled)
                        if (change is ConversationChange.Remove) window.remove(change.id)
                        project(window.ordered())
                    }
                }
                if (local.value.accountId == account && local.value.loaded) local.update { it.copy(rows = rows) }
            }
        }
    }

    /** Row projection for the screen; runs on [work]. */
    private fun project(rows: List<ConversationSummary>): ImmutableList<ConversationItem> = rows.map { row ->
        ConversationItem(
            row.id,
            row.title,
            // The last message, or nothing: no placeholder word. An archived row without a preview says so.
            when (val preview = row.preview) {
                is ConversationPreview.Text -> localizeAgentBridgePreview(row.ai, preview.text)
                    ?: UiText.Untrusted(preview.text, UntrustedKind.Excerpt)
                is ConversationPreview.VoiceNote -> {
                    val duration = preview.durationText
                    val voiceText = if (duration != null) {
                        uiText(R.string.ui_voice_message_duration, UiText.Code(duration))
                    } else {
                        uiText(R.string.ui_voice_message)
                    }
                    val author = preview.author?.takeIf { it.isNotBlank() }
                    if (author != null) {
                        uiText(R.string.ui_group_preview_author, UiText.Untrusted(author, UntrustedKind.Name), voiceText)
                    } else {
                        voiceText
                    }
                }
                ConversationPreview.Attachment -> uiText(R.string.ui_attachment)
                ConversationPreview.None -> if (row.archived) uiText(R.string.ui_archived) else UiText.Empty
            },
            row.unread.toString(),
            row.isUnread,
            row.lastActivity.rowTime(),
            muted = row.muted,
            group = row.group,
            groupId = row.groupId,
            identifier = row.titleIsIdentifier,
            ai = row.ai,
            peer = row.peer,
            unreadMentions = row.unreadMentions,
            readLogSeq = row.readLogSeq,
            lastLogSeq = row.lastLogSeq
        )
    }.toPersistentList()

    private suspend fun current(expected: Long, generation: Long) {
        currentCoroutineContext().ensureActive()
        if (ticket != expected || !session.status.value.isLive() || session.status.value.generation != generation) {
            throw CancellationException("retired session")
        }
    }
}
private fun ClientResult.Failed.notice(state: ConversationsState, subject: UiText) = state.copy(
    problem = failureSentence(problem.code, problem.statusName, problem.check),
    problemKind = problem.kind,
    unavailable = null,
    unavailableReason = null
)
private fun ClientResult.Unavailable.notice(state: ConversationsState, subject: UiText) = state.copy(
    unavailable = when (reason) {
        UnavailableReason.FEATURE_NOT_INSTALLED -> uiText(R.string.ui_value_is_not_included_in_this_build_yet, subject)
        UnavailableReason.UNSUPPORTED_BY_CORE -> uiText(R.string.ui_value_is_not_available_in_this_version, subject)
        UnavailableReason.CUSTODY_PROVIDER_REQUIRED -> uiText(R.string.ui_value_requires_secure_account_access_on_this_device, subject)
    },
    unavailableReason = reason,
    problem = null,
    problemKind = null
)
private fun ClientResult<Int>.countOrNull(): Int? = (this as? ClientResult.Ready)?.value
private fun Long?.rowTime(): UiText = if (this == null || this <= 0L) UiText.Empty else UiText.RelativeTime(this)

internal fun localizeAgentBridgePreview(ai: Boolean, text: String): UiText? {
    val trimmed = text.trim()
    if (trimmed.isEmpty()) return null
    val bracketCode = if (trimmed.endsWith(']')) {
        val open = trimmed.lastIndexOf('[')
        if (open >= 0) trimmed.substring(open + 1, trimmed.length - 1) else null
    } else {
        null
    }
    val snake = trimmed.lowercase(java.util.Locale.ROOT).replace(' ', '_')
    // Dedicated PRX bridge status tokens (`[prx_restarted]`, `[approval_unavailable]`, `bridge connection lost`)
    // are localized even on secondary devices where hosted-agent classification is still hydrating.
    return when {
        bracketCode == "prx_restarted" -> uiText(R.string.conversations_agent_restarted)
        bracketCode == "approval_unavailable" -> uiText(R.string.conversations_agent_approval_unavailable)
        snake == "bridge_connection_lost" -> uiText(R.string.conversations_agent_bridge_lost)
        !ai -> null
        else -> null
    }
}
