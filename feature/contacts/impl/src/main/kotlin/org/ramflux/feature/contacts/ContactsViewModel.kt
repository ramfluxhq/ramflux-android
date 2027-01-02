// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.contacts
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import kotlinx.collections.immutable.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.ramflux.data.*
import org.ramflux.designsystem.*
import org.ramflux.designsystem.kit.InvitationQr
import org.ramflux.designsystem.kit.KitMyContactCardModel
import org.ramflux.designsystem.kit.QrCodeDecoder
import org.ramflux.feature.contacts.impl.R

/**
 * Contacts, the strangers area, sent requests and blocked contacts, each read through the repository's windowed
 * pages into a bounded [PageWindow]. Filtering runs in the data layer over the SDK snapshot, off the main thread.
 * While visible, the screen follows the contact journal topics through the shared event hub and reloads the
 * window of the affected kind.
 */
@HiltViewModel
class ContactsViewModel @Inject constructor(
    private val directory: ContactDirectoryRepository,
    private val accounts: AccountAccessRepository,
    private val session: ClientSessionRepository,
    private val identity: ContactIdentityRepository = UnavailableContactIdentity,
    private val avatars: AvatarRepository = NoOpAvatarRepository,
    private val security: AccountSecurityRepository = UnavailableAccountSecurityRepository
) : ViewModel() {
    private val local = MutableStateFlow(ContactsState())
    private val channel = Channel<ContactsEvent>(Channel.BUFFERED)
    val events = channel.receiveAsFlow()

    /** The identity change sheet; its accept runs only from [ContactsAction.AcceptIdentity]. */
    private val review = IdentityReview(identity, viewModelScope) { account, contact, _, _ -> reread(account, contact) }

    /** The latest `contact.identity_changed` payload per contact, kept in memory (the status read may carry no new anchor). */
    private val changes = object : LinkedHashMap<String, IdentityChange>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, IdentityChange>) = size > MAX_CHANGES
    }
    val state = combine(local, session.status, review.state) { screen, status, sheet ->
        if (status.phase == ClientPhase.OPEN) screen.copy(review = sheet) else ContactsState(problem = uiText(R.string.contacts_closed))
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000, replayExpirationMillis = 0), ContactsState())
    private var request: Job? = null
    private var reopening: Job? = null
    private var lookupJob: Job? = null
    private var queryJob: Job? = null
    private var watch: Job? = null
    private var avatarJob: Job? = null
    private var myCardJob: Job? = null
    private var myCardQr: InvitationQr? = null
    private var watchedAccount: String? = null
    private var visible = false
    private var needsResumeRefresh = false
    private var pendingWatchReload = false
    private var ticket = 0L
    private var activeAccount: String? = null
    private var commands: List<ContactCommand> = emptyList()
    private val window = PageWindow<PersonItem>(WINDOW_PAGES) { it.id }
    private val lifecycle = viewModelScope.launch {
        session.status.map { it.phase to it.generation }.distinctUntilChanged().collect { (phase, _) ->
            request?.cancel()
            avatarJob?.cancel()
            clearMyCard()
            stopWatch()
            commands = emptyList()
            ticket++
            activeAccount = null
            needsResumeRefresh = false
            local.value = ContactsState(tab = local.value.tab)
            if (phase == ClientPhase.OPEN && session.status.value.isLive()) read()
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
                    ticket++
                    local.update { it.copy(loading = false, loadingMore = false) }
                    wasPausedWhileOpen = true
                } else {
                    wasPausedWhileOpen = false
                }
            } else if (wasPausedWhileOpen) {
                wasPausedWhileOpen = false
                if (local.value.page == ContactsPage.LIST && local.value.approval == null) {
                    if (visible) {
                        needsResumeRefresh = false
                        read()
                    } else {
                        needsResumeRefresh = true
                    }
                } else if (local.value.page == ContactsPage.MY_CARD && local.value.myCard.failed) {
                    loadMyCard()
                } else if (visible) {
                    activeAccount?.let(::startWatch)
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
            clearMyCard()
            stopWatch()
            activeAccount = null
            read()
        }
    }

    fun onAction(action: ContactsAction) {
        val overlayAction = action == ContactsAction.Confirm || action == ContactsAction.Deny || action is ContactsAction.Visible
        if (local.value.approval != null && !overlayAction) {
            return
        }
        when (action) {
            ContactsAction.Confirm -> if (local.value.approval != null && request?.isActive != true) executeApproved()
            ContactsAction.Deny -> {
                request?.cancel()
                ticket++
                commands = emptyList()
                local.update { it.copy(approval = null, loading = false) }
            }
            ContactsAction.Refresh -> {
                val status = session.status.value
                if (status.phase != ClientPhase.OPEN) {
                    if (status.phase != ClientPhase.OPENING && reopening?.isActive != true) {
                        reopening = viewModelScope.launch { session.foreground() }
                    }
                } else if (status.isLive() && request?.isActive != true && local.value.page == ContactsPage.LIST) {
                    needsResumeRefresh = false
                    read()
                }
            }
            ContactsAction.LoadMore -> if (request?.isActive != true && window.next != null) readPage(forward = true)
            ContactsAction.LoadPrevious -> if (request?.isActive != true && window.previous != null) readPage(forward = false)
            ContactsAction.SetupAccount -> event(ContactsEvent.SetupAccount)
            is ContactsAction.Visible -> {
                val wasVisible = visible
                visible = action.visible
                if (visible) {
                    if (session.status.value.isLive()) {
                        activeAccount?.let(::startWatch)
                        val canRefresh = needsResumeRefresh &&
                            local.value.page == ContactsPage.LIST &&
                            local.value.approval == null &&
                            request?.isActive != true
                        if (canRefresh) {
                            needsResumeRefresh = false
                            read()
                        }
                    }
                } else {
                    if (wasVisible || local.value.loaded || watch != null) {
                        needsResumeRefresh = true
                    }
                    stopWatch()
                }
            }
            ContactsAction.Back -> if (local.value.page == ContactsPage.LIST) {
                event(ContactsEvent.Back)
            } else {
                request?.cancel()
                clearMyCard()
                ticket++
                review.close()
                val nested = local.value.page == ContactsPage.DECLINE
                val back = if (nested) ContactsPage.DETAIL else ContactsPage.LIST
                local.update {
                    it.copy(
                        page = back,
                        selected = if (back == ContactsPage.LIST) null else it.selected,
                        selectedIds = persistentSetOf(),
                        loading = false,
                        unavailable = null,
                        identity = if (nested) it.identity else null,
                        myCard = KitMyContactCardModel()
                    )
                }
                // Changes that arrived while another page was open were not read (the watch reads the list only on
                // the list), so returning to the list reloads it.
                if (back == ContactsPage.LIST) read()
            }
            is ContactsAction.Tab -> if (local.value.tab != action.tab) {
                request?.cancel()
                queryJob?.cancel()
                ticket++
                local.value = ContactsState(tab = action.tab, accountLabel = local.value.accountLabel)
                read()
            }
            is ContactsAction.Query -> {
                val text = action.text.take(MAX_QUERY)
                if (text == local.value.query) return
                local.update { it.copy(query = text) }
                queryJob?.cancel()
                queryJob = viewModelScope.launch {
                    delay(QUERY_DEBOUNCE_MS)
                    request?.cancel()
                    read()
                }
            }
            is ContactsAction.Address -> {
                // A lookup still in flight answers for the old text: retire it so its reply can never reach the new field.
                // Only a lookup is retired here; a submit or approved operation is never cancelled by typing.
                val lookup = lookupJob?.takeIf { it === request && it.isActive }
                if (lookup != null) {
                    lookup.cancel()
                    ticket++
                }
                local.update {
                    it.copy(
                        address = action.text.take(MAX_ADDRESS),
                        loading = if (lookup != null) false else it.loading,
                        unavailable = null,
                        username = null,
                        openMessage = ""
                    )
                }
            }
            is ContactsAction.OpenMessage -> local.update {
                it.copy(openMessage = action.text.take(4096), problem = null)
            }
            ContactsAction.SendOpenMessage -> sendOpenMessage()
            is ContactsAction.Select -> local.value.rows.find { it.id == action.id }?.let { row ->
                request?.cancel()
                ticket++
                review.close()
                local.update {
                    it.copy(
                        page = ContactsPage.DETAIL,
                        selected = row,
                        unavailable = null,
                        problem = null,
                        loading = false,
                        identity = null
                    )
                }
                if (!row.request && !row.blocked) readIdentity()
            }
            is ContactsAction.Toggle -> if (local.value.rows.any { it.id == action.id && it.inbound }) {
                local.update {
                    it.copy(
                        selectedIds = if (action.id in it.selectedIds) {
                            (it.selectedIds - action.id).toPersistentSet()
                        } else {
                            (it.selectedIds + action.id).toPersistentSet()
                        }
                    )
                }
            }
            is ContactsAction.Page -> {
                if (action.page == ContactsPage.DECLINE && local.value.selected == null) return
                if (action.page == ContactsPage.BATCH && local.value.tab != ContactsTab.STRANGERS) return
                request?.cancel()
                ticket++
                if (action.page != ContactsPage.MY_CARD) clearMyCard()
                local.update {
                    it.copy(
                        page = action.page,
                        unavailable = null,
                        problem = null,
                        loading = false,
                        myCard = if (action.page == ContactsPage.MY_CARD) it.myCard else KitMyContactCardModel()
                    )
                }
                if (action.page == ContactsPage.MY_CARD) loadMyCard()
            }
            ContactsAction.ReloadMyCard -> loadMyCard()
            ContactsAction.ReviewIdentity -> openReview()
            ContactsAction.AcceptIdentity -> review.accept()
            ContactsAction.LaterIdentity -> review.later()
            is ContactsAction.Operate -> preflight(action.operation)
            ContactsAction.Message -> openConversation(call = false)
            ContactsAction.Call -> openConversation(call = true)
        }
    }

    /** Addresses the contact's direct conversation by root anchor and opens chat or call; the profile stays as it is. */
    private fun openConversation(call: Boolean) {
        val row = local.value.selected ?: return
        val root = row.root ?: return
        if (row.request || row.blocked || row.requestPending) return
        if (call && row.ai && !row.voiceCallCapable) return
        val owner = activeAccount ?: return
        request?.cancel()
        val expected = ++ticket
        val generation = session.status.value.generation
        local.update { it.copy(loading = true, problem = null, unavailable = null) }
        request = viewModelScope.launch {
            try {
                if (account(expected, generation, owner) == null) return@launch
                val result = directory.conversation(owner, root)
                current(expected, generation)
                if (account(expected, generation, owner) == null) return@launch
                when (result) {
                    is ClientResult.Ready -> result.value?.let { conversationId ->
                        channel.send(
                            if (call) ContactsEvent.OpenCall(owner, conversationId) else ContactsEvent.OpenChat(owner, conversationId)
                        )
                    } ?: local.update { it.copy(unavailable = uiText(R.string.contacts_no_conversation)) }
                    is ClientResult.Failed -> local.update { it.copy(problem = result.problem.message()) }
                    is ClientResult.Unavailable -> local.update { it.copy(unavailable = result.reason.message()) }
                }
            } finally {
                if (expected == ticket) local.update { it.copy(loading = false) }
            }
        }
    }

    fun lendMyCardQr(block: ((Int, Int) -> Boolean) -> Unit) {
        myCardQr?.lend(block)
    }

    override fun onCleared() {
        clearMyCard()
        super.onCleared()
    }

    private fun clearMyCard() {
        myCardJob?.cancel()
        myCardJob = null
        myCardQr?.close()
        myCardQr = null
    }

    private fun loadMyCard() {
        clearMyCard()
        if (!session.status.value.isLive()) {
            local.update { it.copy(myCard = KitMyContactCardModel(loading = false, failed = true)) }
            return
        }
        val generation = session.status.value.generation
        local.update { it.copy(myCard = KitMyContactCardModel(loading = true, displayName = it.accountLabel)) }
        myCardJob = viewModelScope.launch {
            val active = (accounts.list() as? ClientResult.Ready)?.value?.let { catalog ->
                catalog.accounts.firstOrNull { it.id == catalog.activeId && it.unlocked }
            }
            if (!session.status.value.isLive() || session.status.value.generation != generation) {
                local.update { it.copy(myCard = KitMyContactCardModel(loading = false, failed = true)) }
                return@launch
            }
            if (active == null) {
                val failureMessage = failureSentence(0, "my_card_active_null", null)
                local.update {
                    it.copy(
                        myCard = KitMyContactCardModel(
                            loading = false,
                            failed = true,
                            failureMessage = failureMessage
                        )
                    )
                }
                return@launch
            }
            val cardResult = directory.ownCard(active.id)
            if (!session.status.value.isLive() || session.status.value.generation != generation) {
                local.update { it.copy(myCard = KitMyContactCardModel(loading = false, failed = true)) }
                return@launch
            }
            val ready = (cardResult as? ClientResult.Ready)?.value
            if (ready == null) {
                val failureMessage = when (cardResult) {
                    is ClientResult.Failed -> cardResult.problem.message()
                    is ClientResult.Unavailable -> cardResult.reason.message()
                    is ClientResult.Ready -> null
                }
                local.update {
                    it.copy(
                        myCard = KitMyContactCardModel(
                            loading = false,
                            failed = true,
                            failureMessage = failureMessage,
                            displayName = active.label
                        )
                    )
                }
                return@launch
            }
            val resolvedName = active.label?.takeIf { it.isNotBlank() }
                ?: QrCodeDecoder.extractV3CardDisplayName(ready.link)
                ?: QrCodeDecoder.extractV3CardDisplayName(ready.text)
            publishMyCard(resolvedName, ready, username = null)
            val usernameStatus = (security.usernameStatus(active.id) as? ClientResult.Ready)?.value
            val claimedUsername = usernameStatus
                ?.takeIf { it.state == USERNAME_STATE_COMMITTED }
                ?.name
                ?.takeIf { it.isNotBlank() }
            if (session.status.value.phase != ClientPhase.OPEN || session.status.value.generation != generation) return@launch
            if (claimedUsername != null) {
                publishMyCard(resolvedName, ready, username = claimedUsername)
            }
        }
    }

    private fun publishMyCard(displayName: String?, card: OwnContactCard, username: String?) {
        val selected = QrCodeDecoder.selectContactCardQrPayload(card.link, card.text, username)
        myCardQr?.close()
        myCardQr = InvitationQr.encode(selected.payload.toCharArray())
        local.update {
            it.copy(
                myCard = KitMyContactCardModel(
                    loading = false,
                    failed = false,
                    displayName = displayName,
                    username = username,
                    cardText = card.text,
                    cardLink = card.link,
                    qrPayload = selected.payload,
                    qrKind = selected.kind,
                    qrModules = myCardQr?.modules ?: 0
                )
            )
        }
    }

    private fun event(event: ContactsEvent) {
        request?.cancel()
        clearMyCard()
        stopWatch()
        ticket++
        activeAccount = null
        local.value = ContactsState()
        viewModelScope.launch { channel.send(event) }
    }

    private suspend fun account(expected: Long, generation: Long, required: String? = null): AccountSummary? {
        val catalog = accounts.list()
        current(expected, generation)
        return when (catalog) {
            is ClientResult.Failed -> {
                clear(problem = catalog.problem.message())
                null
            }
            is ClientResult.Unavailable -> {
                clear(unavailable = catalog.reason.message())
                null
            }
            is ClientResult.Ready -> {
                val selected = catalog.value.accounts.find { it.id == catalog.value.activeId && it.unlocked }
                if (selected == null) {
                    clear(required = true)
                    null
                } else if (required != null && selected.id != required) {
                    clear(problem = uiText(R.string.contacts_account_changed))
                    null
                } else {
                    selected
                }
            }
        }
    }

    private fun clear(problem: UiText? = null, unavailable: UiText? = null, required: Boolean = false) {
        activeAccount = null
        stopWatch()
        local.value = ContactsState(
            tab = local.value.tab, query = local.value.query, problem = problem, unavailable = unavailable, accountRequired = required
        )
    }

    /** Reads the first page of the selected tab into a fresh window, hydrating cached rows on frame 0 when available. */
    private fun read() {
        if (!session.status.value.isLive()) return
        val expected = ++ticket
        val generation = session.status.value.generation
        val tab = local.value.tab
        val query = local.value.query
        val hydratedFromCache = seedCachedTab(tab, query)
        if (!hydratedFromCache) {
            local.update { it.copy(loading = !it.loaded, problem = null, unavailable = null) }
        }
        request = viewModelScope.launch {
            try {
                val selected = account(expected, generation) ?: return@launch
                val result = page(selected.id, tab, query, null)
                current(expected, generation)
                if (account(expected, generation, selected.id) == null) return@launch
                activeAccount = selected.id
                if (visible) startWatch(selected.id)
                val uncertain = directory.attempts(selected.id).filter { it.phase == ContactAttemptPhase.UNKNOWN }
                    .map { uiText(R.string.contacts_unknown_operation, UiText.Data(it.operationId)) }.toPersistentList()
                when (result) {
                    is ClientResult.Ready -> {
                        window.reset(result.value)
                        val rows = window.rows().toPersistentList()
                        local.update {
                            val updatedSelected = it.selected?.let { sel ->
                                rows.find { row -> row.id == sel.id || row.principal == sel.principal } ?: sel
                            }
                            it.copy(
                                loaded = true, accountLabel = selected.label, uncertain = uncertain,
                                rows = rows,
                                selected = updatedSelected,
                                hasMore = window.next != null, hasBefore = window.previous != null
                            )
                        }
                        if (tab == ContactsTab.CONTACTS) loadAvatars(selected.id, rows)
                    }
                    is ClientResult.Failed -> local.update { it.copy(uncertain = uncertain, problem = result.problem.message()) }
                    is ClientResult.Unavailable -> local.update { it.copy(uncertain = uncertain, unavailable = result.reason.message()) }
                }
            } finally {
                if (expected == ticket) {
                    local.update { it.copy(loading = false) }
                    if (pendingWatchReload) {
                        pendingWatchReload = false
                        if (visible && local.value.approval == null) {
                            read()
                        }
                    }
                }
            }
        }
    }

    private fun readPage(forward: Boolean) {
        val owner = activeAccount ?: return
        val cursor = (if (forward) window.next else window.previous) ?: return
        val expected = ++ticket
        val generation = session.status.value.generation
        val tab = local.value.tab
        val query = local.value.query
        local.update { it.copy(loadingMore = true) }
        request = viewModelScope.launch {
            try {
                val result = page(owner, tab, query, cursor)
                current(expected, generation)
                when (result) {
                    is ClientResult.Ready -> {
                        if (forward) window.append(result.value) else window.prepend(result.value)
                        val rows = window.rows().toPersistentList()
                        local.update {
                            it.copy(
                                rows = rows, hasMore = window.next != null, hasBefore = window.previous != null
                            )
                        }
                        if (tab == ContactsTab.CONTACTS) loadAvatars(owner, rows)
                    }
                    is ClientResult.Failed -> local.update { it.copy(problem = result.problem.message()) }
                    is ClientResult.Unavailable -> local.update { it.copy(unavailable = result.reason.message()) }
                }
            } finally {
                if (expected == ticket) local.update { it.copy(loadingMore = false) }
            }
        }
    }

    private suspend fun page(account: String, tab: ContactsTab, query: String, cursor: String?): ClientResult<WindowedPage<PersonItem>> =
        when (tab) {
            ContactsTab.CONTACTS, ContactsTab.BLOCKED -> directory.contactPage(
                account,
                if (tab == ContactsTab.BLOCKED) ContactListScope.BLOCKED else ContactListScope.ACCEPTED,
                query,
                cursor
            ).map { it.person(blocked = tab == ContactsTab.BLOCKED) }
            ContactsTab.STRANGERS, ContactsTab.SENT -> directory.requestPage(
                account,
                if (tab == ContactsTab.STRANGERS) ContactRequestScope.STRANGERS else ContactRequestScope.SENT,
                query,
                cursor
            ).map { it.person() }
        }

    /** One shared subscription while the screen is visible; cancelled when it leaves the screen. */
    private fun startWatch(account: String) {
        if (watch?.isActive == true && watchedAccount == account) return
        stopWatch()
        watchedAccount = account
        val generation = session.status.value.generation
        watch = viewModelScope.launch {
            launch {
                identity.changes(account).collect { signal ->
                    if (session.status.value.generation != generation || activeAccount != account) return@collect
                    when (signal) {
                        is IdentitySignal.Changed -> applyChange(signal.change)
                        IdentitySignal.Resync -> readIdentity()
                        is IdentitySignal.DevicesChanged -> Unit
                    }
                }
            }
            directory.changes(account).conflate().collect { result ->
                if (session.status.value.generation != generation || activeAccount != account) return@collect
                val change = (result as? ClientResult.Ready)?.value ?: return@collect
                val state = local.value
                val affects = when (change) {
                    ContactChange.RELOAD -> true
                    ContactChange.CONTACTS -> state.tab == ContactsTab.CONTACTS || state.tab == ContactsTab.BLOCKED
                    ContactChange.REQUESTS -> state.tab != ContactsTab.BLOCKED
                }
                if (!affects || state.approval != null) return@collect
                val refreshDetail = state.page == ContactsPage.DETAIL &&
                    (state.selected?.requestPending == true || state.selected?.ai == true)
                if (state.page == ContactsPage.LIST || refreshDetail) {
                    if (request?.isActive == true) {
                        pendingWatchReload = true
                    } else {
                        read()
                    }
                }
            }
        }
    }

    private fun stopWatch() {
        watch?.cancel()
        watch = null
        watchedAccount = null
    }

    /** Reads the identity state of the selected contact. The anchor of a changed identity is kept for the sheet. */
    private fun readIdentity() {
        val row = local.value.selected ?: return
        val root = row.root ?: return
        val owner = activeAccount ?: return
        val generation = session.status.value.generation
        viewModelScope.launch {
            val result = identity.identity(owner, root)
            if (session.status.value.generation != generation || local.value.selected?.root != root) return@launch
            when (result) {
                is ClientResult.Ready -> {
                    val (state, change) = result.value
                    // A status that carries no anchor does not erase the one an event already delivered.
                    if (change != null) changes[root] = change else if (state != IdentityState.CHANGED) changes.remove(root)
                    local.update { it.copy(identity = ContactIdentityItem(state, loaded = true)) }
                    changes[root]?.let(review::update)
                }
                // The SDK has no identity state yet (typed unavailable) or the read failed: a neutral line, never a badge.
                is ClientResult.Failed, is ClientResult.Unavailable -> local.update {
                    it.copy(identity = ContactIdentityItem(IdentityState.UNKNOWN, loaded = true))
                }
            }
        }
    }

    /** A `contact.identity_changed` event: replaces the older change of that contact and updates the page and the open sheet. */
    private fun applyChange(change: IdentityChange) {
        changes[change.contact] = change
        review.update(change)
        if (local.value.selected?.root == change.contact) {
            local.update { it.copy(identity = ContactIdentityItem(IdentityState.CHANGED, loaded = true)) }
        }
    }

    private fun openReview() {
        val row = local.value.selected ?: return
        val root = row.root ?: return
        val owner = activeAccount ?: return
        if (local.value.identity?.state != IdentityState.CHANGED) return
        val change = changes[root]
        review.open(owner, root, change, change?.username, change?.aiFlag ?: row.ai)
    }

    /** After an accept attempt: the status is read again, whatever the outcome. */
    private fun reread(account: String, contact: String) {
        if (activeAccount != account) return
        if (local.value.selected?.root == contact) readIdentity()
    }

    private fun preflight(operation: ContactOperation) {
        if (request?.isActive == true || !session.status.value.isLive()) return
        // An `@name` is looked up first; the request goes out only for the name the lookup found.
        if (operation == ContactOperation.ADD && local.value.usernameNeedsLookup()) {
            lookupUsername()
            return
        }
        val selected = local.value.selected
        when (operation) {
            ContactOperation.ACCEPT, ContactOperation.DECLINE, ContactOperation.BLOCK -> if (selected?.inbound != true) return
            ContactOperation.REMOVE, ContactOperation.BLOCK_CONTACT -> if (selected == null || selected.request || selected.blocked) return
            ContactOperation.UNBLOCK -> if (selected == null || selected.request || !selected.blocked) return
            ContactOperation.BATCH_DECLINE -> if (local.value.selectedIds.isEmpty()) return
            ContactOperation.ADD -> if (local.value.address.isBlank()) return
            ContactOperation.REPORT, ContactOperation.REPLY -> {
                local.update { it.copy(unavailable = uiText(R.string.contacts_sdk_unavailable)) }
                return
            }
        }
        val expected = ++ticket
        val generation = session.status.value.generation
        request = viewModelScope.launch {
            try {
                val active = account(expected, generation, activeAccount) ?: return@launch
                val result = directory.availability(operation)
                current(expected, generation)
                if (account(expected, generation, active.id) == null) return@launch
                when (result) {
                    is ClientResult.Ready -> {
                        val targets = when (operation) {
                            ContactOperation.ADD -> listOf(local.value.address)
                            ContactOperation.BATCH_DECLINE -> local.value.rows.filter { it.id in local.value.selectedIds }.map { it.id }
                            else -> listOfNotNull(selected?.id)
                        }
                        if (targets.isEmpty()) return@launch
                        val uncertain = directory.attempts(active.id)
                            .find { it.phase == ContactAttemptPhase.UNKNOWN && it.target in targets }
                        if (uncertain != null) {
                            val notice = uiText(R.string.contacts_unknown_operation, UiText.Data(uncertain.operationId))
                            local.update { it.copy(problem = notice) }
                            return@launch
                        }
                        val actual = if (operation == ContactOperation.BATCH_DECLINE) ContactOperation.DECLINE else operation
                        commands = targets.map { target ->
                            ContactCommand(
                                active.id, java.util.UUID.randomUUID().toString(), actual, target,
                                local.value.rows.find {
                                    it.id == target
                                }?.principal ?: selected?.principal ?: target
                            )
                        }
                        val shown = when (operation) {
                            ContactOperation.ADD -> targets
                            ContactOperation.BATCH_DECLINE -> local.value.rows.filter { it.id in local.value.selectedIds }.map { it.label }
                            else -> listOfNotNull(selected?.label)
                        }
                        local.update {
                            val accountLabel = active.label?.takeIf { label -> label.isNotBlank() }
                                ?: it.accountLabel?.takeIf { label -> label.isNotBlank() }.orEmpty()
                            val approval = ContactApproval(
                                accountLabel,
                                operation.label(),
                                shown.toPersistentList(),
                                operation.explanation(),
                                operation
                            )
                            it.copy(approval = approval, unavailable = null)
                        }
                    }
                    is ClientResult.Unavailable -> local.update { it.copy(unavailable = result.reason.message()) }
                    is ClientResult.Failed -> local.update { it.copy(problem = result.problem.message()) }
                }
            } finally {
                if (expected == ticket) local.update { it.copy(loading = false) }
            }
        }
    }

    private fun lookupUsername() {
        val query = local.value.address.trim()
        val name = query.removePrefix(USERNAME_PREFIX.toString())
        if (name.isEmpty()) return
        val expected = ++ticket
        val generation = session.status.value.generation
        local.update { it.copy(loading = true, username = null, problem = null, unavailable = null) }
        lookupJob = viewModelScope.launch {
            try {
                val active = account(expected, generation, activeAccount) ?: return@launch
                val result = directory.resolveUsername(active.id, name)
                current(expected, generation)
                if (account(expected, generation, active.id) == null) return@launch
                local.update {
                    it.copy(
                        username = when (result) {
                            is ClientResult.Ready -> UsernameLookup.Found(
                                query,
                                name,
                                result.value.displayName,
                                result.value.bio,
                                result.value.reachOpen
                            )
                            is ClientResult.Failed -> UsernameLookup.Failed(usernameLookupMessage(result.problem))
                            is ClientResult.Unavailable -> UsernameLookup.Failed(result.reason.message())
                        }
                    )
                }
            } finally {
                if (expected == ticket) local.update { it.copy(loading = false) }
            }
        }
        request = lookupJob
    }

    private fun usernameLookupMessage(problem: ClientProblem): UiText = when (problem.check) {
        "not_found" -> uiText(R.string.contacts_username_not_found)
        "invalid_username" -> uiText(R.string.contacts_username_invalid)
        "rate_limited", "capacity" -> problem.retryAfterSecs?.let { uiText(R.string.contacts_username_retry, UiText.Data(it.toString())) }
            ?: uiText(R.string.contacts_username_unreachable)
        "directory_unavailable" -> uiText(R.string.contacts_username_unreachable)
        else -> problem.message()
    }

    private fun openSendMessage(problem: ClientProblem): UiText = when (problem.check) {
        "reach_closed" -> uiText(R.string.contacts_open_reach_closed)
        "recipient_blocked" -> uiText(R.string.contacts_open_recipient_blocked)
        "recipient_policy_unavailable" -> uiText(R.string.contacts_open_policy_unavailable)
        "send_cost_required", "send_cost_rejected" -> uiText(R.string.contacts_open_send_cost)
        else -> problem.message()
    }

    private fun sendOpenMessage() {
        val found = local.value.visibleUsername() as? UsernameLookup.Found ?: return
        if (!found.reachOpen) return
        val text = local.value.openMessage.trim()
        if (text.isEmpty() || request?.isActive == true) return
        val expected = ++ticket
        val generation = session.status.value.generation
        local.update { it.copy(loading = true, submitting = true, problem = null, unavailable = null) }
        request = viewModelScope.launch {
            try {
                val active = account(expected, generation, activeAccount) ?: return@launch
                val result = directory.startOpenConversation(active.id, found.name, text)
                current(expected, generation)
                if (account(expected, generation, active.id) == null) return@launch
                when (result) {
                    is ClientResult.Ready -> {
                        local.update {
                            it.copy(
                                page = ContactsPage.LIST,
                                address = "",
                                openMessage = "",
                                username = null,
                                problem = null,
                                unavailable = null
                            )
                        }
                        result.value?.let { conversationId ->
                            channel.send(ContactsEvent.OpenChat(active.id, conversationId))
                        } ?: read()
                    }
                    is ClientResult.Failed -> local.update { it.copy(problem = openSendMessage(result.problem)) }
                    is ClientResult.Unavailable -> local.update { it.copy(unavailable = result.reason.message()) }
                }
            } finally {
                if (expected == ticket) local.update { it.copy(loading = false, submitting = false) }
            }
        }
    }

    private fun executeApproved() {
        if (request?.isActive == true || commands.isEmpty()) return
        val prepared = commands
        val expected = ++ticket
        val generation = session.status.value.generation
        local.update { it.copy(loading = true, submitting = true, approval = null, operationNotice = null, problem = null) }
        request = viewModelScope.launch {
            var done = false
            try {
                for (command in prepared) {
                    if (account(expected, generation, command.account) == null) return@launch
                    val result = directory.submit(command, confirmed = true)
                    current(expected, generation)
                    if (account(expected, generation, command.account) == null) return@launch
                    clientDebugEvent(
                        "contacts.submit:" + command.operation.name + "." + when (result) {
                            is ClientResult.Ready -> "ok"
                            is ClientResult.Failed ->
                                "failed:" + (result.problem.statusName ?: result.problem.code) + ".outcome:" + result.problem.outcome.name +
                                    (result.problem.reason?.let { ".reason:" + it.name } ?: "")
                            is ClientResult.Unavailable -> "unavailable:" + result.reason.name
                        }
                    )
                    when (result) {
                        is ClientResult.Ready -> {
                            window.remove(command.target)
                            local.update { it.copy(operationNotice = uiText(R.string.contacts_confirmed_refresh)) }
                        }
                        is ClientResult.Unavailable -> {
                            local.update { it.copy(unavailable = result.reason.message()) }
                            return@launch
                        }
                        is ClientResult.Failed -> {
                            local.update {
                                it.copy(
                                    problem = if (result.problem.outcome == ClientOutcome.UNKNOWN) {
                                        uiText(R.string.contacts_unknown_operation, UiText.Data(command.operationId))
                                    } else {
                                        result.problem.message()
                                    }
                                )
                            }
                            return@launch
                        }
                    }
                }
                done = true
            } finally {
                commands = emptyList()
                local.update { it.copy(submitting = false) }
                if (expected == ticket) local.update { it.copy(loading = false) }
            }
            if (!done) return@launch
            val operation = prepared.first().operation
            if (operation == ContactOperation.REMOVE || operation == ContactOperation.BLOCK_CONTACT) {
                activeAccount?.let { acct ->
                    prepared.forEach { command ->
                        avatars.evictContact(acct, command.principal)
                    }
                }
                local.update { state ->
                    val removedPrincipals = prepared.map { it.principal }.toSet()
                    state.copy(avatarPaths = state.avatarPaths.filterKeys { it !in removedPrincipals }.toPersistentMap())
                }
            }
            if (operation != ContactOperation.ADD) {
                // The acted-on row left this list; show the list without it and reload the window.
                local.update {
                    it.copy(
                        page = ContactsPage.LIST, selected = null, selectedIds = persistentSetOf(), rows = window.rows().toPersistentList()
                    )
                }
                read()
            }
        }
    }

    private fun seedCachedTab(tab: ContactsTab, query: String): Boolean {
        if (local.value.loaded || query.isNotBlank()) return false
        val cachedAccount = accounts.cachedActiveAccount() ?: return false
        val cachedRows: List<PersonItem> = when (tab) {
            ContactsTab.CONTACTS -> directory.cachedContacts(cachedAccount.id, ContactListScope.ACCEPTED)
                ?.map { it.person(blocked = false) }
            ContactsTab.BLOCKED -> directory.cachedContacts(cachedAccount.id, ContactListScope.BLOCKED)
                ?.map { it.person(blocked = true) }
            ContactsTab.STRANGERS -> directory.cachedRequests(cachedAccount.id, ContactRequestScope.STRANGERS)
                ?.map { it.person() }
            ContactsTab.SENT -> directory.cachedRequests(cachedAccount.id, ContactRequestScope.SENT)
                ?.map { it.person() }
        } ?: return false
        val cachedAvatars = if (tab == ContactsTab.CONTACTS) {
            buildMap<String, String> {
                putAll(local.value.avatarPaths)
                for (row in cachedRows) {
                    avatars.cachedContactPath(cachedAccount.id, row.principal)?.let { put(row.principal, it) }
                }
            }.toPersistentMap()
        } else {
            local.value.avatarPaths
        }
        local.update {
            it.copy(
                loaded = true,
                loading = false,
                accountLabel = cachedAccount.label,
                rows = cachedRows.toPersistentList(),
                avatarPaths = cachedAvatars,
                problem = null,
                unavailable = null
            )
        }
        return true
    }

    private fun loadAvatars(account: String, rows: List<PersonItem>) {
        val contacts = rows.asSequence().filter { !it.request && !it.blocked }.map { it.principal }.distinct().toList()
        if (contacts.isEmpty()) return
        val immediate = LinkedHashMap<String, String>(local.value.avatarPaths)
        var immediateChanged = false
        for (principal in contacts) {
            val cached = avatars.cachedContactPath(account, principal)
            if (cached != null && immediate[principal] != cached) {
                immediate[principal] = cached
                immediateChanged = true
            }
        }
        if (immediateChanged && activeAccount == account) {
            local.update { it.copy(avatarPaths = immediate.toPersistentMap()) }
        }
        avatarJob?.cancel()
        avatarJob = viewModelScope.launch {
            val limiter = Semaphore(AVATAR_CONCURRENCY)
            val nextIndex = AtomicInteger(0)
            val workers = minOf(AVATAR_CONCURRENCY, contacts.size)
            coroutineScope {
                repeat(workers) {
                    launch {
                        while (true) {
                            val idx = nextIndex.getAndIncrement()
                            if (idx >= contacts.size) break
                            val principal = contacts[idx]
                            val res = limiter.withPermit {
                                avatars.getContact(account, principal, includeBytes = true)
                            }
                            if (res is ClientResult.Ready && activeAccount == account) {
                                val path = res.value.localPath
                                local.update { state ->
                                    val current = state.avatarPaths[principal]
                                    when {
                                        path != null && current != path ->
                                            state.copy(avatarPaths = (state.avatarPaths + (principal to path)).toPersistentMap())
                                        path == null && current != null ->
                                            state.copy(avatarPaths = (state.avatarPaths - principal).toPersistentMap())
                                        else -> state
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private suspend fun current(expected: Long, generation: Long) {
        currentCoroutineContext().ensureActive()
        if (expected != ticket || generation != session.status.value.generation || !session.status.value.isLive()) {
            throw CancellationException("retired contacts")
        }
    }

    private companion object {
        /** Six pages of the repository's page size: at most 600 rows held. */
        const val WINDOW_PAGES = 6
        const val AVATAR_CONCURRENCY = 5
        const val MAX_QUERY = 256
        const val MAX_ADDRESS = 64 * 1024
        const val QUERY_DEBOUNCE_MS = 250L
        const val MAX_CHANGES = 64
    }
}

private inline fun <T, R> ClientResult<WindowedPage<T>>.map(transform: (T) -> R): ClientResult<WindowedPage<R>> = when (this) {
    is ClientResult.Ready -> ClientResult.Ready(WindowedPage(value.rows.map(transform), value.next, value.previous))
    is ClientResult.Failed -> this
    is ClientResult.Unavailable -> this
}

private fun ContactSummary.person(blocked: Boolean): PersonItem {
    val pending = !blocked && requestPending
    return PersonItem(
        id,
        principal,
        name?.takeIf { it.isNotBlank() } ?: principal,
        uiText(
            when {
                blocked -> R.string.contacts_blocked
                pending -> R.string.contacts_request_sent_pending
                else -> R.string.contacts_accepted
            }
        ),
        false,
        root = root,
        blocked = blocked,
        ai = ai,
        requestPending = pending,
        voiceCallCapable = !blocked && voiceCallCapable
    )
}

private fun ContactRequestSummary.person() = PersonItem(
    id, principal, name?.takeIf { it.isNotBlank() } ?: principal, status.message(), true,
    direction == RequestDirection.INBOUND, note,
    UiText.Quantity(R.plurals.contacts_messages, messageCount), UiText.DateTime(expiresAt),
    root = root,
    ai = ai,
    voiceCallCapable = voiceCallCapable
)

private fun ClientProblem.message() = failureSentence(code, statusName, check)
private fun UnavailableReason.message() = uiText(
    when (this) {
        UnavailableReason.FEATURE_NOT_INSTALLED -> R.string.contacts_action_unavailable
        UnavailableReason.CUSTODY_PROVIDER_REQUIRED -> R.string.contacts_custody_unavailable
        UnavailableReason.UNSUPPORTED_BY_CORE -> R.string.contacts_sdk_unavailable
    }
)
private fun ContactRequestStatus.message() = uiText(
    when (this) {
        ContactRequestStatus.PENDING -> R.string.contacts_pending
        ContactRequestStatus.ACCEPTED -> R.string.contacts_accepted
        ContactRequestStatus.DECLINED -> R.string.contacts_declined
        ContactRequestStatus.BLOCKED -> R.string.contacts_blocked
        ContactRequestStatus.EXPIRED -> R.string.contacts_expired
        ContactRequestStatus.UNKNOWN -> R.string.contacts_unknown
    }
)
private fun ContactOperation.label() = uiText(
    when (this) {
        ContactOperation.ADD -> R.string.contacts_send_request
        ContactOperation.ACCEPT -> R.string.contacts_accept
        ContactOperation.DECLINE, ContactOperation.BATCH_DECLINE -> R.string.contacts_decline
        ContactOperation.BLOCK, ContactOperation.BLOCK_CONTACT -> R.string.contacts_block
        ContactOperation.REPORT -> R.string.contacts_report
        ContactOperation.REPLY -> R.string.contacts_reply
        ContactOperation.REMOVE -> R.string.contacts_remove
        ContactOperation.UNBLOCK -> R.string.contacts_unblock
    }
)

private fun ContactOperation.explanation(): UiText? = when (this) {
    ContactOperation.REMOVE -> uiText(R.string.contacts_remove_explanation)
    ContactOperation.BLOCK, ContactOperation.BLOCK_CONTACT -> uiText(R.string.contacts_block_explanation)
    ContactOperation.UNBLOCK -> uiText(R.string.contacts_unblock_explanation)
    ContactOperation.DECLINE, ContactOperation.BATCH_DECLINE -> uiText(R.string.contacts_decline_explanation)
    else -> null
}

private const val USERNAME_STATE_COMMITTED = "committed"
