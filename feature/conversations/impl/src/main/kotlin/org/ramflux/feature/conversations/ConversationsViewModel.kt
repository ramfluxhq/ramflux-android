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
    private val media: MediaRepository?,
    private val drafts: ChatDraftRepository?,
    private val localSearch: LocalSearchRepository,
    @Suppress("UNUSED_PARAMETER") marker: Boolean
) : ViewModel() {
    @Inject constructor(
        directory: ConversationDirectoryRepository,
        accounts: AccountAccessRepository,
        session: ClientSessionRepository,
        identity: ContactIdentityRepository,
        avatars: AvatarRepository,
        mlsGroups: MlsGroupSession,
        media: MediaRepository,
        drafts: ChatDraftRepository,
        localSearch: LocalSearchRepository
    ) : this(directory, accounts, session, identity, avatars, mlsGroups, media, drafts, localSearch, true)

    constructor(
        directory: ConversationDirectoryRepository,
        accounts: AccountAccessRepository,
        session: ClientSessionRepository,
        identity: ContactIdentityRepository = UnavailableContactIdentity,
        avatars: AvatarRepository = NoOpAvatarRepository
    ) : this(directory, accounts, session, identity, avatars, null, null, null, UnavailableLocalSearchRepository(), true)

    constructor(
        directory: ConversationDirectoryRepository,
        accounts: AccountAccessRepository,
        session: ClientSessionRepository,
        identity: ContactIdentityRepository,
        avatars: AvatarRepository,
        mlsGroups: MlsGroupSession?
    ) : this(directory, accounts, session, identity, avatars, mlsGroups, null, null, UnavailableLocalSearchRepository(), true)

    constructor(
        directory: ConversationDirectoryRepository,
        accounts: AccountAccessRepository,
        session: ClientSessionRepository,
        media: MediaRepository,
        drafts: ChatDraftRepository,
        localSearch: LocalSearchRepository = UnavailableLocalSearchRepository()
    ) : this(directory, accounts, session, UnavailableContactIdentity, NoOpAvatarRepository, null, media, drafts, localSearch, true)
    private val local = MutableStateFlow(ConversationsState())
    private val directoryMlsRevision = MutableStateFlow(0L)
    private val channel = Channel<ConversationsEvent>(Channel.BUFFERED)
    val events = channel.receiveAsFlow()

    @OptIn(ExperimentalCoroutinesApi::class)
    private val mlsSnapshots: Flow<Map<String, MlsGroupLiveState>> =
        local.map { it.accountId }.distinctUntilChanged().flatMapLatest { accountId ->
            if (accountId == null || mlsGroups == null) flowOf(emptyMap()) else mlsGroups.liveStates(accountId)
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    private val mlsResolvedAvatars: Flow<Map<String, MlsResolvedAvatar>> =
        local.map { it.accountId }.distinctUntilChanged().flatMapLatest { accountId ->
            if (accountId == null || mlsGroups == null) flowOf(emptyMap()) else mlsGroups.resolvedAvatars(accountId)
        }

    val state = combine(
        local,
        session.status,
        mlsSnapshots,
        mlsResolvedAvatars,
        directoryMlsRevision
    ) { value, status, snapshots, resolvedAvatars, baseRev ->
        if (status.phase != ClientPhase.OPEN) {
            ConversationsState(problem = uiText(R.string.ui_private_data_is_closed))
        } else {
            overlayMlsGroups(value, snapshots, resolvedAvatars, baseRev)
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000, replayExpirationMillis = 0), ConversationsState())
    private var request: Job? = null
    private var reopening: Job? = null
    private var opening: Job? = null
    private var avatarJob: Job? = null
    private var searchJob: Job? = null
    private var cursor: String? = null
    private var ticket = 0L

    /** Merging, sorting and row projection run here, never on the main thread. */
    @VisibleForTesting var work: CoroutineDispatcher = Dispatchers.Default
    private val window = ConversationWindow()
    private val archivedWindow = ConversationWindow()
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
            windowLock.withLock {
                window.clear()
                archivedWindow.clear()
            }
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
            windowLock.withLock {
                window.clear()
                archivedWindow.clear()
            }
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
            is ConversationsAction.Open -> if (
                opening?.isActive != true &&
                (findRow(action.id) != null || NotepadSpec.isNotepadId(action.id))
            ) {
                open(action.id)
            }
            ConversationsAction.OpenNotepad -> if (opening?.isActive != true) openNotepad()
            ConversationsAction.OpenArchived -> local.update { it.copy(viewingArchived = true, menuTarget = null) }
            ConversationsAction.CloseArchived -> local.update { it.copy(viewingArchived = false, menuTarget = null) }
            is ConversationsAction.OpenRowMenu -> {
                val targetRow = findRow(action.id)
                local.update { it.copy(menuTarget = targetRow) }
            }
            ConversationsAction.DismissRowMenu -> local.update { it.copy(menuTarget = null) }
            is ConversationsAction.TogglePin -> togglePin(action.id)
            is ConversationsAction.ToggleArchive -> toggleArchive(action.id)
            is ConversationsAction.HideConversation -> hideConversation(action.id)
            is ConversationsAction.AskDeleteConversation -> {
                val targetRow = findRow(action.id)
                local.update { it.copy(menuTarget = null, confirmDeleteTarget = targetRow) }
            }
            ConversationsAction.DismissDeleteConversation -> if (!local.value.mutatingConversation) {
                local.update { it.copy(confirmDeleteTarget = null) }
            }
            ConversationsAction.ConfirmDeleteConversation -> confirmDeleteConversation()
            is ConversationsAction.SearchQueryChanged -> updateSearchQuery(action.query)
        }
    }

    private fun findRow(id: String): ConversationItem? = local.value.rows.firstOrNull { it.id == id }
        ?: local.value.archivedRows.firstOrNull { it.id == id }
        ?: local.value.searchResults.firstOrNull { it.id == id }

    private fun togglePin(id: String) {
        if (!session.status.value.isLive()) return
        val accountId = local.value.accountId ?: return
        val row = findRow(id) ?: run {
            local.update { it.copy(menuTarget = null) }
            return
        }
        val nextPinned = !row.pinned
        local.update { it.copy(menuTarget = null, problem = null, unavailable = null) }
        viewModelScope.launch {
            val res = if (row.group && row.groupId != null && mlsGroups != null) {
                mlsGroups.pinGroup(accountId, row.groupId, nextPinned)
            } else {
                directory.setPinned(accountId, row.id, nextPinned, row.groupId)
            }
            if (local.value.accountId != accountId) return@launch
            when (res) {
                is ClientResult.Ready -> {
                    updatePinLocally(row.id, nextPinned)
                    if (request?.isActive != true) read(more = false, userRefresh = false)
                }
                is ClientResult.Failed -> local.update { res.notice(it, uiText(R.string.ui_conversations)) }
                is ClientResult.Unavailable -> local.update { res.notice(it, uiText(R.string.ui_conversations)) }
            }
        }
    }

    private fun openNotepad() {
        if (!session.status.value.isLive()) return
        val expected = ++ticket
        val generation = session.status.value.generation
        request?.cancel()
        local.update { it.copy(opening = true, refreshing = false, problem = null, unavailable = null) }
        request = viewModelScope.launch {
            try {
                val activeAccount = local.value.accountId
                    ?: account(expected, generation)?.id
                    ?: return@launch
                val fallbackRow = local.value.rows.firstOrNull { it.isNotepad || NotepadSpec.isNotepadId(it.id) }
                    ?: local.value.archivedRows.firstOrNull { it.isNotepad || NotepadSpec.isNotepadId(it.id) }
                val resolvedId = when (val lookup = directory.getNotepad(activeAccount)) {
                    is ClientResult.Ready -> lookup.value.id
                    is ClientResult.Failed -> fallbackRow?.id ?: run {
                        local.update { lookup.notice(it, uiText(R.string.notepad_title)) }
                        return@launch
                    }
                    is ClientResult.Unavailable -> fallbackRow?.id ?: run {
                        local.update { lookup.notice(it, uiText(R.string.notepad_title)) }
                        return@launch
                    }
                }
                current(expected, generation)
                account(expected, generation, activeAccount) ?: return@launch
                when (val avail = directory.openAvailability(activeAccount, resolvedId)) {
                    is ClientResult.Ready -> {
                        if (local.value.rows.none { it.id == resolvedId }) {
                            runCatching { directory.setHidden(activeAccount, resolvedId, hidden = false) }
                        }
                        channel.send(ConversationsEvent.OpenChat(activeAccount, resolvedId, NotepadSpec.DEFAULT_TITLE, null))
                    }
                    is ClientResult.Failed -> local.update { avail.notice(it, uiText(R.string.notepad_title)) }
                    is ClientResult.Unavailable -> local.update { avail.notice(it, uiText(R.string.notepad_title)) }
                }
            } finally {
                if (expected == ticket) local.update { it.copy(opening = false) }
            }
        }
        opening = request
    }

    private fun updateSearchQuery(rawQuery: String) {
        searchJob?.cancel()
        val trimmed = rawQuery.trim()
        local.update {
            it.copy(
                searchQuery = rawQuery,
                searchResults = if (trimmed.isEmpty()) persistentListOf() else it.searchResults
            )
        }
        if (trimmed.isEmpty() || !session.status.value.isLive()) return
        val accountId = local.value.accountId ?: return
        searchJob = viewModelScope.launch {
            val hits = ArrayList<ConversationItem>()
            if (NotepadSpec.matchesTitleQuery(trimmed)) {
                val visibleNotepad = local.value.rows.firstOrNull { it.isNotepad || NotepadSpec.isNotepadId(it.id) }
                if (visibleNotepad == null) {
                    val fetched = (directory.getNotepad(accountId) as? ClientResult.Ready)?.value
                    if (fetched != null) {
                        hits += project(listOf(fetched))
                    }
                }
            }
            val remoteHits = (localSearch.query(accountId, trimmed) as? ClientResult.Ready)?.value.orEmpty()
            for (hit in remoteHits) {
                if (hits.any { it.id == hit.conversationId }) continue
                val existing = local.value.rows.firstOrNull { it.id == hit.conversationId }
                    ?: local.value.archivedRows.firstOrNull { it.id == hit.conversationId }
                val isNotepadHit = existing?.isNotepad == true || hit.isNotepad || NotepadSpec.isNotepadId(hit.conversationId)
                val snippetText = hit.snippet.trim()
                val summary = if (snippetText.isNotEmpty()) {
                    UiText.Untrusted(snippetText, UntrustedKind.Excerpt)
                } else if (isNotepadHit) {
                    uiText(R.string.notepad_subtitle)
                } else {
                    existing?.summary ?: UiText.Empty
                }
                hits += ConversationItem(
                    id = hit.conversationId,
                    title = if (isNotepadHit) NotepadSpec.DEFAULT_TITLE else (existing?.title ?: hit.conversationId),
                    summary = summary,
                    unread = "0",
                    hasUnread = false,
                    timestamp = hit.timestamp.takeIf { it > 0L }?.let(::normalizeEpochSeconds).rowTime(),
                    muted = existing?.muted ?: false,
                    pinned = existing?.pinned ?: false,
                    pinOrder = existing?.pinOrder,
                    isNotepad = isNotepadHit,
                    group = existing?.group ?: (hit.groupId != null),
                    groupId = existing?.groupId ?: hit.groupId,
                    identifier = if (isNotepadHit) false else (existing?.identifier ?: (existing == null)),
                    ai = if (isNotepadHit) false else (existing?.ai ?: false),
                    peer = if (isNotepadHit) null else existing?.peer,
                    archived = existing?.archived ?: false
                )
            }
            if (local.value.accountId == accountId && local.value.searchQuery.trim() == trimmed) {
                local.update { it.copy(searchResults = hits.toPersistentList()) }
            }
        }
    }

    private fun toggleArchive(id: String) {
        if (!session.status.value.isLive()) return
        val accountId = local.value.accountId ?: return
        val row = findRow(id) ?: run {
            local.update { it.copy(menuTarget = null) }
            return
        }
        val nextArchived = !row.archived
        local.update { it.copy(menuTarget = null, problem = null, unavailable = null) }
        viewModelScope.launch {
            val res = if (row.group && row.groupId != null && mlsGroups != null) {
                mlsGroups.archiveGroup(accountId, row.groupId, nextArchived)
            } else {
                directory.setArchived(accountId, row.id, nextArchived, row.groupId)
            }
            if (local.value.accountId != accountId) return@launch
            when (res) {
                is ClientResult.Ready -> {
                    moveArchiveLocally(row.id, nextArchived)
                    if (request?.isActive != true) read(more = false, userRefresh = false)
                }
                is ClientResult.Failed -> local.update { res.notice(it, uiText(R.string.ui_conversations)) }
                is ClientResult.Unavailable -> local.update { res.notice(it, uiText(R.string.ui_conversations)) }
            }
        }
    }

    private fun hideConversation(id: String) {
        if (!session.status.value.isLive()) return
        val accountId = local.value.accountId ?: return
        val row = findRow(id) ?: run {
            local.update { it.copy(menuTarget = null) }
            return
        }
        local.update { it.copy(menuTarget = null, problem = null, unavailable = null) }
        viewModelScope.launch {
            val res = if (row.group && row.groupId != null && mlsGroups != null) {
                mlsGroups.hideGroup(accountId, row.groupId, hidden = true)
            } else {
                directory.setHidden(accountId, row.id, hidden = true, row.groupId)
            }
            if (local.value.accountId != accountId) return@launch
            when (res) {
                is ClientResult.Ready -> {
                    removeRowLocally(row.id)
                    if (request?.isActive != true) read(more = false, userRefresh = false)
                }
                is ClientResult.Failed -> local.update { res.notice(it, uiText(R.string.ui_conversations)) }
                is ClientResult.Unavailable -> local.update { res.notice(it, uiText(R.string.ui_conversations)) }
            }
        }
    }

    private fun confirmDeleteConversation() {
        if (!session.status.value.isLive() || local.value.mutatingConversation) return
        val accountId = local.value.accountId ?: return
        val row = local.value.confirmDeleteTarget ?: return
        local.update { it.copy(mutatingConversation = true, problem = null, unavailable = null) }
        viewModelScope.launch {
            try {
                val res = if (row.group && row.groupId != null && mlsGroups != null) {
                    mlsGroups.purgeGroup(accountId, row.groupId)
                } else {
                    directory.purge(accountId, row.id, row.groupId)
                }
                if (local.value.accountId != accountId) return@launch
                when (res) {
                    is ClientResult.Ready -> {
                        if (!row.group) {
                            runCatching { media?.purgeConversation(accountId, row.id) }
                            runCatching { drafts?.clear(accountId, row.id) }
                        }
                        local.update { it.copy(confirmDeleteTarget = null, mutatingConversation = false) }
                        if (row.isNotepad || NotepadSpec.isNotepadId(row.id)) {
                            clearNotepadLocally(row.id)
                        } else {
                            removeRowLocally(row.id)
                        }
                        if (request?.isActive != true) read(more = false, userRefresh = false)
                    }
                    is ClientResult.Failed -> local.update {
                        res.notice(it.copy(confirmDeleteTarget = null, mutatingConversation = false), uiText(R.string.ui_conversations))
                    }
                    is ClientResult.Unavailable -> local.update {
                        res.notice(it.copy(confirmDeleteTarget = null, mutatingConversation = false), uiText(R.string.ui_conversations))
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Unexpected runtime failures still settle cleanly in finally without crashing the host UI thread.
            } finally {
                local.update { it.copy(confirmDeleteTarget = null, mutatingConversation = false) }
            }
        }
    }

    private suspend fun moveArchiveLocally(id: String, archived: Boolean) {
        val (nextRows, nextArchived) = withContext(work) {
            windowLock.withLock {
                val existing = (window.ordered().firstOrNull { it.id == id } ?: archivedWindow.ordered().firstOrNull { it.id == id })
                if (existing != null) {
                    val updated = existing.copy(archived = archived)
                    if (archived) {
                        window.remove(id)
                        archivedWindow.upsert(updated, titled = true)
                    } else {
                        archivedWindow.remove(id)
                        window.upsert(updated, titled = true)
                    }
                }
                project(window.ordered()) to project(archivedWindow.ordered())
            }
        }
        local.update {
            it.copy(
                rows = nextRows,
                archivedRows = nextArchived,
                archivedCount = nextArchived.size
            )
        }
    }

    private suspend fun updatePinLocally(id: String, pinned: Boolean) {
        val nextPinOrder = if (pinned) System.currentTimeMillis() else null
        val (nextRows, nextArchived) = withContext(work) {
            windowLock.withLock {
                window.ordered().firstOrNull { it.id == id }?.let { existing ->
                    window.upsert(existing.copy(pinned = pinned, pinOrder = nextPinOrder), titled = true)
                }
                archivedWindow.ordered().firstOrNull { it.id == id }?.let { existing ->
                    archivedWindow.upsert(existing.copy(pinned = pinned, pinOrder = nextPinOrder), titled = true)
                }
                project(window.ordered()) to project(archivedWindow.ordered())
            }
        }
        local.update {
            it.copy(
                rows = nextRows,
                archivedRows = nextArchived,
                archivedCount = nextArchived.size
            )
        }
    }

    private suspend fun clearNotepadLocally(id: String) {
        val (nextRows, nextArchived) = withContext(work) {
            windowLock.withLock {
                window.ordered().firstOrNull { it.id == id }?.let { existing ->
                    window.upsert(
                        existing.copy(preview = ConversationPreview.None, unread = 0uL, isUnread = false),
                        titled = true
                    )
                }
                project(window.ordered()) to project(archivedWindow.ordered())
            }
        }
        local.update {
            it.copy(
                rows = nextRows,
                archivedRows = nextArchived,
                archivedCount = nextArchived.size
            )
        }
    }

    private suspend fun removeRowLocally(id: String) {
        val (nextRows, nextArchived) = withContext(work) {
            windowLock.withLock {
                window.remove(id)
                archivedWindow.remove(id)
                project(window.ordered()) to project(archivedWindow.ordered())
            }
        }
        local.update {
            it.copy(
                rows = nextRows,
                archivedRows = nextArchived,
                archivedCount = nextArchived.size
            )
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
                        val archivedPageRows = if (!more) {
                            (directory.archivedPage(selected.id, null) as? ClientResult.Ready)?.value?.rows.orEmpty()
                        } else {
                            emptyList()
                        }
                        current(expected, generation)
                        val (rows, archivedRows, added) = withContext(work) {
                            windowLock.withLock {
                                if (!more) {
                                    window.clear()
                                    archivedWindow.clear()
                                }
                                val activeFromPage = result.value.rows.filter { !it.archived && !it.hidden }
                                val archivedFromPage = result.value.rows.filter { it.archived && !it.hidden }
                                val kept = window.merge(activeFromPage)
                                if (archivedFromPage.isNotEmpty()) archivedWindow.merge(archivedFromPage)
                                if (archivedPageRows.isNotEmpty()) {
                                    archivedWindow.merge(archivedPageRows.filter { it.archived && !it.hidden })
                                }
                                Triple(project(window.ordered()), project(archivedWindow.ordered()), kept)
                            }
                        }
                        current(expected, generation)
                        cursor = next
                        val requests = if (more) previous.requests else directory.pendingRequests(selected.id).countOrNull()
                        current(expected, generation)
                        if (!more) directoryMlsRevision.value = mlsRevAtRead
                        local.update { latest ->
                            ConversationsState(
                                accountId = selected.id, accountLabel = selected.label ?: selected.id,
                                rows = rows, loaded = true, hasMore = cursor != null, autoLoad = added > 0, requests = requests,
                                changedPeers = latest.changedPeers,
                                avatarPaths = latest.avatarPaths,
                                groupAvatarPaths = latest.groupAvatarPaths,
                                groupAvatarIds = latest.groupAvatarIds,
                                archivedRows = archivedRows,
                                archivedCount = archivedRows.size,
                                viewingArchived = latest.viewingArchived,
                                menuTarget = latest.menuTarget?.id?.let { id ->
                                    rows.firstOrNull { it.id == id } ?: archivedRows.firstOrNull { it.id == id }
                                },
                                confirmDeleteTarget = latest.confirmDeleteTarget?.id?.let { id ->
                                    rows.firstOrNull { it.id == id } ?: archivedRows.firstOrNull { it.id == id }
                                },
                                mutatingConversation = latest.mutatingConversation,
                                searchQuery = latest.searchQuery,
                                searchResults = latest.searchResults,
                                unavailable = if (more) latest.unavailable else null,
                                unavailableReason = if (more) latest.unavailableReason else null
                            )
                        }
                        loadAvatars(selected.id, rows + archivedRows)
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
        val immediatePeers = LinkedHashMap<String, String>(local.value.avatarPaths)
        var peersChanged = false
        for (peer in peers) {
            val cached = avatars.cachedContactPath(account, peer)
            if (cached != null && immediatePeers[peer] != cached) {
                immediatePeers[peer] = cached
                peersChanged = true
            }
        }
        if (peersChanged && local.value.accountId == account) {
            local.update { it.copy(avatarPaths = immediatePeers.toPersistentMap()) }
        }
        avatarJob?.cancel()
        avatarJob = viewModelScope.launch {
            val limiter = Semaphore(AVATAR_CONCURRENCY)
            val mls = mlsGroups
            coroutineScope {
                for (peer in peers) {
                    launch {
                        val res = limiter.withPermit { avatars.getContact(account, peer, includeBytes = true) }
                        if (res is ClientResult.Ready && local.value.accountId == account) {
                            val path = res.value.localPath
                            local.update { state ->
                                val current = state.avatarPaths[peer]
                                when {
                                    path != null && current != path ->
                                        state.copy(avatarPaths = (state.avatarPaths + (peer to path)).toPersistentMap())
                                    path == null && current != null ->
                                        state.copy(avatarPaths = (state.avatarPaths - peer).toPersistentMap())
                                    else -> state
                                }
                            }
                        }
                    }
                }
                if (mls != null) {
                    for (groupId in groupIds) {
                        launch {
                            val res = limiter.withPermit { mls.loadAvatar(account, groupId) }
                            if (res is ClientResult.Ready && local.value.accountId == account) {
                                val path = res.value.path
                                val avatarId = res.value.avatar?.avatarId
                                local.update { state ->
                                    if (path != null) {
                                        val nextPaths = if (state.groupAvatarPaths[groupId] == path) {
                                            state.groupAvatarPaths
                                        } else {
                                            (state.groupAvatarPaths + (groupId to path)).toPersistentMap()
                                        }
                                        val nextIds = if (!avatarId.isNullOrBlank() && state.groupAvatarIds[groupId] != avatarId) {
                                            (state.groupAvatarIds + (groupId to avatarId)).toPersistentMap()
                                        } else {
                                            state.groupAvatarIds
                                        }
                                        if (nextPaths === state.groupAvatarPaths && nextIds === state.groupAvatarIds) {
                                            state
                                        } else {
                                            state.copy(groupAvatarPaths = nextPaths, groupAvatarIds = nextIds)
                                        }
                                    } else if (groupId in state.groupAvatarPaths || groupId in state.groupAvatarIds) {
                                        state.copy(
                                            groupAvatarPaths = (state.groupAvatarPaths - groupId).toPersistentMap(),
                                            groupAvatarIds = (state.groupAvatarIds - groupId).toPersistentMap()
                                        )
                                    } else {
                                        state
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private companion object {
        const val AVATAR_CONCURRENCY = 5
        const val EPOCH_MILLIS_THRESHOLD = 100_000_000_000L
        const val MILLIS_PER_SECOND = 1_000L

        fun normalizeEpochSeconds(value: Long): Long =
            if (value > EPOCH_MILLIS_THRESHOLD || value < -EPOCH_MILLIS_THRESHOLD) value / MILLIS_PER_SECOND else value

        fun overlayMlsGroups(
            state: ConversationsState,
            snapshots: Map<String, MlsGroupLiveState>,
            resolvedAvatars: Map<String, MlsResolvedAvatar>,
            baseRev: Long
        ): ConversationsState {
            val nextAvatarPaths = LinkedHashMap<String, String>(state.groupAvatarPaths)
            val nextAvatarIds = LinkedHashMap<String, String>(state.groupAvatarIds)
            for ((gid, resolved) in resolvedAvatars) {
                nextAvatarPaths[gid] = resolved.path
                if (resolved.avatarId.isNotBlank()) {
                    nextAvatarIds[gid] = resolved.avatarId
                }
            }
            for ((gid, snap) in snapshots) {
                val snapId = snap.avatarId
                val snapPath = snap.avatarPath
                if (snapId == null) {
                    if (snap.revision > baseRev || gid !in resolvedAvatars) {
                        nextAvatarPaths.remove(gid)
                        nextAvatarIds.remove(gid)
                    }
                } else if (snapPath != null) {
                    nextAvatarPaths[gid] = snapPath
                    nextAvatarIds[gid] = snapId
                } else if (nextAvatarIds[gid] != null && nextAvatarIds[gid] != snapId) {
                    nextAvatarPaths.remove(gid)
                    nextAvatarIds.remove(gid)
                }
            }
            val avatarsChanged = nextAvatarPaths != state.groupAvatarPaths || nextAvatarIds != state.groupAvatarIds
            val withAvatars = if (avatarsChanged) {
                state.copy(
                    groupAvatarPaths = nextAvatarPaths.toPersistentMap(),
                    groupAvatarIds = nextAvatarIds.toPersistentMap()
                )
            } else {
                state
            }
            if (snapshots.isEmpty() || (withAvatars.rows.isEmpty() && withAvatars.archivedRows.isEmpty())) return withAvatars
            fun updateItem(item: ConversationItem): ConversationItem {
                if (!item.group || item.groupId == null) return item
                val snap = snapshots[item.groupId] ?: return item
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
                if (!isNewer) return item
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
                val nextPinned = if (snap.revision > baseRev) snap.pinned else item.pinned
                val nextPinOrder = if (snap.revision > baseRev) snap.pinOrder else item.pinOrder
                val nextArchived = if (snap.revision > baseRev) snap.archived else item.archived
                return item.copy(
                    unread = nextUnread,
                    hasUnread = nextHasUnread,
                    unreadMentions = nextMentions,
                    readLogSeq = snap.readLogSeq,
                    lastLogSeq = nextLastLogSeq,
                    timestamp = nextTimestamp,
                    muted = nextMuted,
                    pinned = nextPinned,
                    pinOrder = nextPinOrder,
                    archived = nextArchived
                )
            }
            val itemOrder = compareByDescending<ConversationItem> { it.pinned }
                .thenBy { if (it.pinned) it.pinOrder ?: Long.MAX_VALUE else 0L }
            val combined = (withAvatars.rows + withAvatars.archivedRows).distinctBy { it.id }
            val nextActive = ArrayList<ConversationItem>(withAvatars.rows.size)
            val nextArchived = ArrayList<ConversationItem>(withAvatars.archivedRows.size)
            for (raw in combined) {
                val snap = if (raw.group && raw.groupId != null) snapshots[raw.groupId] else null
                if (snap != null && snap.revision > baseRev && snap.hidden) continue
                val updated = updateItem(raw)
                if (updated.archived) nextArchived += updated else nextActive += updated
            }
            val activeList = nextActive.sortedWith(itemOrder).toPersistentList()
            val archivedList = nextArchived.sortedWith(itemOrder).toPersistentList()
            return if (
                activeList == withAvatars.rows &&
                archivedList == withAvatars.archivedRows &&
                archivedList.size == withAvatars.archivedCount
            ) {
                withAvatars
            } else {
                withAvatars.copy(
                    rows = activeList,
                    archivedRows = archivedList,
                    archivedCount = archivedList.size
                )
            }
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
                        val row = findRow(id)
                        val isNotepad = row?.isNotepad == true || NotepadSpec.isNotepadId(id)
                        if (isNotepad && local.value.rows.none { it.id == id }) {
                            runCatching { directory.setHidden(accountId, id, hidden = false) }
                        }
                        val resolvedTitle = when {
                            isNotepad -> NotepadSpec.DEFAULT_TITLE
                            row != null -> row.shownTitle
                            else -> id
                        }
                        channel.send(ConversationsEvent.OpenChat(accountId, id, resolvedTitle, row?.groupId))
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
        mlsGroups?.watch(account)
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
                val (rows, archivedRows) = withContext(work) {
                    windowLock.withLock {
                        if (change is ConversationChange.Upsert) {
                            if (change.row.hidden) {
                                window.remove(change.row.id)
                                archivedWindow.remove(change.row.id)
                            } else if (change.row.archived) {
                                window.remove(change.row.id)
                                archivedWindow.upsert(change.row, change.titled)
                            } else {
                                archivedWindow.remove(change.row.id)
                                window.upsert(change.row, change.titled)
                            }
                        }
                        if (change is ConversationChange.Remove) {
                            window.remove(change.id)
                            archivedWindow.remove(change.id)
                        }
                        project(window.ordered()) to project(archivedWindow.ordered())
                    }
                }
                if (local.value.accountId == account && local.value.loaded) {
                    local.update {
                        it.copy(
                            rows = rows,
                            archivedRows = archivedRows,
                            archivedCount = archivedRows.size
                        )
                    }
                }
            }
        }
    }

    /** Row projection for the screen; runs on [work]. */
    private fun project(rows: List<ConversationSummary>): ImmutableList<ConversationItem> = rows.map { row ->
        val notepad = row.isNotepad || NotepadSpec.isNotepadId(row.id)
        ConversationItem(
            row.id,
            if (notepad) NotepadSpec.DEFAULT_TITLE else row.title,
            // The last message, or nothing: no placeholder word. An archived row without a preview says so.
            when (val preview = row.preview) {
                is ConversationPreview.Text -> localizeAgentBridgePreview(row.ai && !notepad, preview.text)
                    ?: UiText.Untrusted(preview.text, UntrustedKind.Excerpt)
                is ConversationPreview.VoiceNote -> {
                    val duration = preview.durationText
                    val voiceText = if (duration != null) {
                        uiText(R.string.ui_voice_message_duration, UiText.Code(duration))
                    } else {
                        uiText(R.string.ui_voice_message)
                    }
                    val author = preview.author?.takeIf { it.isNotBlank() && !notepad }
                    if (author != null) {
                        uiText(R.string.ui_group_preview_author, UiText.Untrusted(author, UntrustedKind.Name), voiceText)
                    } else {
                        voiceText
                    }
                }
                ConversationPreview.Attachment -> uiText(R.string.ui_attachment)
                ConversationPreview.None -> when {
                    notepad -> uiText(R.string.notepad_subtitle)
                    row.archived -> uiText(R.string.ui_archived)
                    else -> UiText.Empty
                }
            },
            if (notepad) "0" else row.unread.toString(),
            if (notepad) false else row.isUnread,
            row.lastActivity.rowTime(),
            muted = if (notepad) false else row.muted,
            pinned = row.pinned,
            pinOrder = row.pinOrder,
            isNotepad = notepad,
            group = if (notepad) false else row.group,
            groupId = if (notepad) null else row.groupId,
            identifier = if (notepad) false else row.titleIsIdentifier,
            ai = if (notepad) false else row.ai,
            peer = if (notepad) null else row.peer,
            unreadMentions = if (notepad) 0L else row.unreadMentions,
            readLogSeq = row.readLogSeq,
            lastLogSeq = row.lastLogSeq,
            archived = if (notepad) false else row.archived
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
