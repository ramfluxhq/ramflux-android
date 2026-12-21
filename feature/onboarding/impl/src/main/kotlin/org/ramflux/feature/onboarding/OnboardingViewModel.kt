// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.onboarding
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import java.security.SecureRandom
import javax.inject.Inject
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentSetOf
import kotlinx.collections.immutable.toPersistentList
import kotlinx.collections.immutable.toPersistentSet
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import org.ramflux.data.*
import org.ramflux.designsystem.UiText
import org.ramflux.designsystem.failureSentence
import org.ramflux.designsystem.uiText
import org.ramflux.feature.onboarding.impl.R

@HiltViewModel
class OnboardingViewModel @Inject constructor(
    private val accounts: AccountAccessRepository,
    private val nodes: NodeSetupRepository,
    private val session: ClientSessionRepository,
    private val ceremony: AccountCeremonyRepository = UnavailableAccountCeremonyRepository(),
    private val confirmTrace: ConfirmTrace = ConfirmTrace {},
    private val security: AccountSecurityRepository = UnavailableAccountSecurityRepository,
    private val biometrics: BiometricUnlockStore = UnavailableBiometricUnlockStore,
    private val credentials: SystemCredentialStore = UnavailableSystemCredentialStore
) : ViewModel() {
    private val local = MutableStateFlow(
        OnboardingState(
            credentialStoreAvailable = credentials.isSupported,
            biometricAvailable = biometrics.availability() == BiometricAvailability.AVAILABLE
        )
    )
    private val channel = Channel<OnboardingEvent>(Channel.BUFFERED)
    val events = channel.receiveAsFlow()
    val state: StateFlow<OnboardingState> = combine(local, session.status) { screen, status ->
        if (status.phase == ClientPhase.OPEN) {
            screen.copy(sessionReady = true)
        } else {
            OnboardingState(
                busy = status.phase == ClientPhase.OPENING,
                notice = OnboardingNotice(uiText(R.string.ui_private_data_is_closed_return_to_the_start))
            )
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000, replayExpirationMillis = 0), OnboardingState())
    private var work: Job? = null
    private var unlockWait: Job? = null
    private var network: Job? = null
    private var joinPoll: Job? = null
    private var joinAccountId: String? = null
    private var joinState: PairingState? = null
    private var phrase: RecoveryPhrase? = null
    private var challengePool: Array<CharArray>? = null
    private var challengeTargets: IntArray? = null
    private var verifiedWords: Array<CharArray>? = null
    private val secureRandom = SecureRandom()

    /** How often and how long the completion step follows `account.status` (shorter in tests). */
    var networkWatch: Pair<Int, Long> = NETWORK_ATTEMPTS to NETWORK_INTERVAL_MS

    /** How often an active `device.pair.join` ceremony polls `device.pair.status` (shorter in tests). */
    var pairingPollIntervalMs: Long = PAIRING_POLL_MS

    /** Delay between post-pairing `accounts.select` retries while Core finishes adopting the account (shorter in tests). */
    var accountSelectRetryMs: Long = ACCOUNT_ADOPT_RETRY_MS

    override fun onCleared() {
        network?.cancel()
        joinPoll?.cancel()
        joinAccountId = null
        joinState = null
        eraseChallengeBuffers()
        super.onCleared()
    }

    private fun eraseChallengeBuffers() {
        phrase?.close()
        phrase = null
        challengePool?.forEach { it.fill('\u0000') }
        challengePool = null
        challengeTargets?.fill(-1)
        challengeTargets = null
        verifiedWords?.forEach { it.fill('\u0000') }
        verifiedWords = null
    }
    private var candidate: DiscoveredNode? = null
    private var pendingUnlock: String? = null
    private var requestedCreate = false
    private var requestedConnection = false
    private var requestedPair = false
    private var requestedRecover = false
    private var requestedDeleteWithRecovery = false
    private var requestedUnlock = ""
    private var awaitingSystemPrompt = false
    private var savedNodes = emptyList<SavedNode>()
    private var ticket = 0L
    private var operationGeneration = 0L
    private var operationTicket = 0L
    private val lifecycle = viewModelScope.launch {
        session.status.map { it.phase to it.generation }.distinctUntilChanged().collect { (phase, _) ->
            work?.cancel()
            network?.cancel()
            joinPoll?.cancel()
            joinAccountId = null
            joinState = null
            ticket++
            candidate = null
            savedNodes = emptyList()
            eraseChallengeBuffers()
            local.value = OnboardingState(
                page = entryPage(),
                unlockAccountId = pendingUnlock,
                credentialStoreAvailable = credentials.isSupported,
                biometricAvailable = biometrics.availability() == BiometricAvailability.AVAILABLE,
                unlockBiometricAvailable = canUnlockWithBiometrics(pendingUnlock)
            )
            if (phase == ClientPhase.OPEN) onAction(OnboardingAction.Refresh)
        }
    }

    // A built-in node's key warning is probed in the background; when core's answer changes the list, it is shown without
    // disturbing a running operation.
    private val nodeRevisions = viewModelScope.launch {
        nodes.revisions.collect {
            val rows = (nodes.list() as? ClientResult.Ready)?.value ?: return@collect
            savedNodes = rows
            local.update { state ->
                if (state.nodesLoaded) {
                    state.copy(nodes = rows.map { row -> row.item() }.toPersistentList(), builtinNodes = unsavedBuiltins())
                } else {
                    state
                }
            }
        }
    }

    /** Opens create, node connection, pairing, recovery, recovery-delete, or local unlock when pushed from startup. */
    fun requestEntry(
        create: Boolean,
        unlockId: String,
        connection: Boolean = false,
        pair: Boolean = false,
        recover: Boolean = false,
        deleteWithRecovery: Boolean = false
    ) {
        requestedCreate = create
        requestedConnection = connection
        requestedPair = pair
        requestedRecover = recover
        requestedDeleteWithRecovery = deleteWithRecovery
        requestedUnlock = unlockId
        if (unlockId.isNotEmpty()) pendingUnlock = unlockId
        if (session.status.value.phase == ClientPhase.OPEN) {
            local.update {
                it.copy(
                    page = entryPage(),
                    unlockAccountId = pendingUnlock,
                    unlockFromList = false,
                    forgetAccountId = null,
                    unlockBiometricAvailable = canUnlockWithBiometrics(pendingUnlock)
                )
            }
        }
    }

    fun onAction(action: OnboardingAction) {
        if (action == OnboardingAction.LifecyclePaused) {
            if (local.value.phraseRevealed) {
                local.update { it.copy(phraseRevealed = false) }
            }
            return
        }
        if (action == OnboardingAction.LifecycleStopped) {
            if (awaitingSystemPrompt || SystemPromptGuard.isActive) {
                if (local.value.phraseRevealed) {
                    local.update { it.copy(phraseRevealed = false) }
                }
                return
            }
            if (local.value.page == OnboardingPage.PHRASE || phrase != null) {
                work?.cancel()
                ticket++
                eraseChallengeBuffers()
                viewModelScope.launch { ceremony.cancel() }
                local.update {
                    it.copy(
                        page = OnboardingPage.CREATE,
                        busy = false,
                        busyMessage = null,
                        phraseSlots = 0,
                        phraseRevealed = false,
                        phraseSavedToPasswordManager = false,
                        protectCeremonyExpired = false,
                        challengePositions = persistentListOf(),
                        challengeChipCount = 0,
                        challengeSelectedChips = persistentListOf(),
                        challengeMismatchedSlots = persistentSetOf(),
                        confirmCancelChallenge = false,
                        notice = OnboardingNotice(uiText(R.string.ui_phrase_session_ended))
                    )
                }
            }
            return
        }
        if (action == OnboardingAction.DismissCancelChallenge) {
            if (local.value.confirmCancelChallenge) {
                local.update { it.copy(confirmCancelChallenge = false) }
            }
            return
        }
        if (action == OnboardingAction.ConfirmCancelChallenge) {
            if (local.value.page == OnboardingPage.CHALLENGE && local.value.confirmCancelChallenge) {
                cancelChallengeAndLeave()
            }
            return
        }
        // The finished ceremony has no step to go back to: back from the created/joined step continues into the account.
        if (action == OnboardingAction.Back && local.value.page == OnboardingPage.CREATED && local.value.createdAccountId != null) {
            onAction(OnboardingAction.ContinueCreated)
            return
        }
        if (action == OnboardingAction.Back && local.value.page == OnboardingPage.PAIR &&
            local.value.pairing.step == JoinPairingStep.COMPLETED && local.value.pairing.accountId != null
        ) {
            onAction(OnboardingAction.ContinueJoined)
            return
        }
        // Back during phrase verification would discard the entire one-time ceremony: confirm before cancelling.
        if (action == OnboardingAction.Back && local.value.page == OnboardingPage.CHALLENGE) {
            local.update { it.copy(confirmCancelChallenge = !it.confirmCancelChallenge) }
            return
        }
        if (action == OnboardingAction.Back) {
            work?.cancel()
            joinPoll?.cancel()
            ticket++
            candidate = null
            val dropCeremony = local.value.page == OnboardingPage.PHRASE ||
                local.value.page == OnboardingPage.CHALLENGE ||
                local.value.page == OnboardingPage.PROTECT
            val dropRecovery = local.value.recovery != null
            val activeJoinAccount = joinAccountId
            val activeJoinState = joinState
            joinAccountId = null
            joinState = null
            eraseChallengeBuffers()
            if (dropCeremony) viewModelScope.launch { ceremony.cancel() }
            if (dropRecovery) {
                local.update { it.copy(recovery = null) }
                viewModelScope.launch { ceremony.cancelRecover() }
            }
            if (activeJoinAccount != null && activeJoinState != null &&
                !activeJoinState.phase.terminal && activeJoinState.phase !in JOIN_FINALIZING_PHASES
            ) {
                viewModelScope.launch {
                    security.cancelPairing(activeJoinAccount, activeJoinState.operationId, activeJoinState.generation)
                }
            }
            if (local.value.page == OnboardingPage.START || leavingEntry()) {
                viewModelScope.launch { channel.send(OnboardingEvent.Back) }
            } else {
                local.update {
                    it.copy(
                        page = when {
                            it.page == OnboardingPage.CONFIRM ||
                                it.page == OnboardingPage.IDENTITY ||
                                it.page == OnboardingPage.IDENTITY_CHANGED ||
                                it.page == OnboardingPage.CONNECTION_FAILED ||
                                it.page == OnboardingPage.OFFLINE ||
                                it.page == OnboardingPage.REFUSED -> OnboardingPage.ADDRESS
                            requestedCreate && (
                                it.page == OnboardingPage.PHRASE ||
                                    it.page == OnboardingPage.CHALLENGE ||
                                    it.page == OnboardingPage.PROTECT ||
                                    it.page == OnboardingPage.CONNECTION
                                ) -> OnboardingPage.CREATE
                            requestedCreate && (
                                it.page == OnboardingPage.ADDRESS ||
                                    it.page == OnboardingPage.DEFAULT_NODE ||
                                    it.page == OnboardingPage.SAVED ||
                                    it.page == OnboardingPage.SAVE_FAILED
                                ) -> OnboardingPage.CONNECTION
                            requestedConnection -> OnboardingPage.CONNECTION
                            else -> OnboardingPage.START
                        },
                        busy = false,
                        busyMessage = null,
                        identity = null,
                        normalizedOrigin = null,
                        notice = null,
                        phraseSlots = 0,
                        phraseRevealed = false,
                        phraseSavedToPasswordManager = false,
                        protectCeremonyExpired = false,
                        challengePositions = persistentListOf(),
                        challengeChipCount = 0,
                        challengeSelectedChips = persistentListOf(),
                        challengeMismatchedSlots = persistentSetOf(),
                        confirmCancelChallenge = false,
                        pairing = JoinPairingState()
                    )
                }
            }
            return
        }
        if (session.status.value.phase != ClientPhase.OPEN || local.value.busy) {
            if (action is OnboardingAction.ConfirmChallenge) {
                val phase = session.status.value.phase
                val busy = local.value.busy
                logConfirm("confirm.ignored.$phase.$busy")
            }
            return
        }
        when (action) {
            OnboardingAction.Refresh -> read()
            is OnboardingAction.Address -> {
                candidate = null
                local.update { it.copy(address = action.value.take(2048), identity = null, normalizedOrigin = null, notice = null) }
            }
            is OnboardingAction.OperatorKey -> {
                if (local.value.page == OnboardingPage.ADDRESS && candidate == null) {
                    local.update { it.copy(operatorKey = action.value.take(4096), operatorKeyIssue = null, notice = null) }
                }
            }
            is OnboardingAction.Page -> page(action.page)
            OnboardingAction.ReviewAddress -> reviewAddress()
            OnboardingAction.Discover -> discover()
            OnboardingAction.Confirm -> confirm()
            is OnboardingAction.ChooseBuiltin -> nodes.builtinNodes.find { it.address == action.address }?.let { node ->
                // The file's operator key is checked against the discovered node exactly as a typed key would be.
                candidate = null
                local.update {
                    it.copy(
                        address = node.address,
                        operatorKey = node.pin,
                        operatorKeyIssue = null,
                        identity = null,
                        notice = null
                    )
                }
                reviewAddress()
            }
            is OnboardingAction.ChooseNode -> {
                val fromSaved = savedNodes.find { it.id == action.id }?.item()
                val fromCandidate = candidate?.node?.takeIf { it.id == action.id }?.item()
                val fromIdentity = local.value.identity?.takeIf { it.id == action.id }?.let { id ->
                    NodeItem(
                        id = id.id,
                        url = id.url,
                        keyChanged = id.keyChanged,
                        isDefault = false,
                        enabled = true,
                        builtin = nodes.builtinNodes.any { it.address.trimEnd('/') == id.url.trimEnd('/') }
                    )
                }
                val node = fromSaved ?: fromCandidate ?: fromIdentity
                if (node != null) {
                    local.update { it.copy(page = OnboardingPage.DEFAULT_NODE, selectedNode = node, notice = null) }
                }
            }
            OnboardingAction.UseNode -> local.value.selectedNode?.let { selected ->
                launch {
                    val result = nodes.select(selected.id)
                    checkCurrent()
                    when (result) {
                        is ClientResult.Ready -> {
                            savedNodes = savedNodes.map { it.copy(isDefault = it.id == selected.id) }
                            local.update {
                                it.copy(
                                    page = when {
                                        requestedConnection -> it.page
                                        requestedCreate -> OnboardingPage.CREATE
                                        else -> OnboardingPage.WELCOME
                                    },
                                    nodes = savedNodes.map { row -> row.item() }.toPersistentList(),
                                    selectedNode = selected.copy(isDefault = true)
                                )
                            }
                            if (requestedConnection) channel.send(OnboardingEvent.Back)
                        }
                        else -> failure(result)
                    }
                }
            }
            OnboardingAction.FinishConnection -> {
                if (requestedConnection) {
                    viewModelScope.launch { channel.send(OnboardingEvent.Back) }
                } else {
                    local.update {
                        it.copy(
                            page = if (requestedCreate) OnboardingPage.CREATE else OnboardingPage.START,
                            notice = null
                        )
                    }
                }
            }
            is OnboardingAction.DisplayName -> if (local.value.page == OnboardingPage.CREATE) {
                local.update { it.copy(displayName = action.value.take(64), notice = null) }
            }
            OnboardingAction.BeginCreate -> beginCreate()
            OnboardingAction.RevealPhrase -> if (local.value.page == OnboardingPage.PHRASE && local.value.phraseSlots > 0) {
                local.update { it.copy(phraseRevealed = true) }
            }
            OnboardingAction.ConcealPhrase -> if (local.value.phraseRevealed) {
                local.update { it.copy(phraseRevealed = false) }
            }
            OnboardingAction.RestartCreate -> {
                eraseChallengeBuffers()
                viewModelScope.launch { ceremony.cancel() }
                local.update {
                    it.copy(
                        page = OnboardingPage.CREATE,
                        phraseSlots = 0,
                        phraseRevealed = false,
                        phraseSavedToPasswordManager = false,
                        protectCeremonyExpired = false,
                        challengePositions = persistentListOf(),
                        challengeChipCount = 0,
                        challengeSelectedChips = persistentListOf(),
                        challengeMismatchedSlots = persistentSetOf(),
                        confirmCancelChallenge = false,
                        notice = null
                    )
                }
            }
            OnboardingAction.LifecyclePaused, OnboardingAction.LifecycleStopped -> Unit
            OnboardingAction.PhraseSaved -> hidePhrase()
            is OnboardingAction.SavePhraseToPasswordManager -> savePhraseToPasswordManager(action.activity)
            is OnboardingAction.SelectChallengeChip -> selectChallengeChip(action.chipIndex)
            is OnboardingAction.ClearChallengeSlot -> clearChallengeSlot(action.slotIndex)
            OnboardingAction.VerifyChallengeWords -> verifyChallengeWords()
            is OnboardingAction.ProtectWithBiometrics -> protectWithBiometrics(action.activity, action.copy)
            is OnboardingAction.ProtectWithAccountCode -> protectWithAccountCode(action)
            is OnboardingAction.UnlockWithBiometrics -> unlockWithBiometrics(action.activity, action.copy)
            is OnboardingAction.FillRecoveryFromPasswordManager -> fillRecoveryFromPasswordManager(action.activity, action.target)
            is OnboardingAction.ConfirmChallenge -> confirmChallenge(action)
            // Continuing selects the new account: the switch publishes an account revision, so the startup gate reads
            // the accounts again and opens the shell instead of the start screens it showed before the ceremony.
            OnboardingAction.ContinueCreated -> local.value.createdAccountId?.let { id ->
                continueIntoAccount(id, waitForAdoption = false)
            }
            is OnboardingAction.SelectAccount -> {
                val known = local.value.accounts.find { it.id == action.id }
                if (known != null && !known.unlocked) {
                    openLocalUnlock(action.id, fromList = true)
                } else {
                    pendingUnlock = null
                    launch {
                        val result = accounts.select(action.id)
                        checkCurrent()
                        when (result) {
                            is ClientResult.Ready -> {
                                session.recheckAppLock()
                                checkCurrent()
                                channel.send(OnboardingEvent.AccountSelected(action.id))
                            }
                            else -> {
                                val listed = (accounts.list() as? ClientResult.Ready)?.value
                                checkCurrent()
                                val locked = listed?.accounts?.firstOrNull { it.id == action.id && !it.unlocked }
                                if (locked != null) {
                                    openLocalUnlock(action.id, fromList = true, catalog = listed)
                                } else {
                                    failure(result)
                                }
                            }
                        }
                    }
                }
            }
            is OnboardingAction.SubmitUnlock -> submitUnlock(action)
            OnboardingAction.UnlockCodeEdited -> {
                val current = local.value
                if (current.page == OnboardingPage.LOCAL_UNLOCK && current.notice?.clearsOnEdit == true) {
                    local.update { it.copy(notice = null) }
                }
            }
            is OnboardingAction.BeginRecover -> beginRecover(action.accountId)
            is OnboardingAction.ForgetAccount -> forgetAccount(action.accountId)
            is OnboardingAction.ConfirmRecover -> confirmRecover(action)
            is OnboardingAction.SubmitJoinPairing -> submitJoinPairing(action)
            is OnboardingAction.ConfirmJoinSas -> confirmJoinSas(action.match)
            OnboardingAction.CancelJoinPairing -> cancelJoinPairing()
            OnboardingAction.ContinueJoined -> local.value.pairing.accountId?.let { id ->
                continueIntoAccount(id, waitForAdoption = true)
            }
            OnboardingAction.Back, OnboardingAction.DismissCancelChallenge, OnboardingAction.ConfirmCancelChallenge -> Unit
            OnboardingAction.RestoreBackup -> if (!local.value.busy) viewModelScope.launch { channel.send(OnboardingEvent.RestoreBackup) }
            is OnboardingAction.SetTermsAccepted -> local.update { it.copy(termsAccepted = action.accepted, notice = null) }
            is OnboardingAction.SelectRecoveryDeleteNode -> local.update { it.copy(recoveryDeleteNodeId = action.nodeId, notice = null) }
            is OnboardingAction.SubmitRecoveryDelete -> submitRecoveryDelete(action)
        }
    }
    private fun entryPage(): OnboardingPage = when {
        requestedUnlock.isNotEmpty() -> {
            pendingUnlock = requestedUnlock
            OnboardingPage.LOCAL_UNLOCK
        }
        requestedCreate -> OnboardingPage.CREATE
        requestedConnection -> OnboardingPage.CONNECTION
        requestedPair -> OnboardingPage.PAIR
        requestedRecover -> OnboardingPage.RECOVER
        requestedDeleteWithRecovery -> OnboardingPage.DELETE_WITH_RECOVERY
        else -> OnboardingPage.START
    }

    private fun leavingEntry(): Boolean {
        val page = local.value.page
        return (requestedCreate && page == OnboardingPage.CREATE) ||
            (requestedConnection && page == OnboardingPage.CONNECTION) ||
            (requestedPair && page == OnboardingPage.PAIR) ||
            (requestedRecover && page == OnboardingPage.RECOVER) ||
            (requestedDeleteWithRecovery && page == OnboardingPage.DELETE_WITH_RECOVERY) ||
            (requestedUnlock.isNotEmpty() && page == OnboardingPage.LOCAL_UNLOCK)
    }

    private fun SavedNode.item(): NodeItem {
        val isBuiltin = builtin || nodes.builtinNodes.any { it.address.trimEnd('/') == url.trimEnd('/') }
        return NodeItem(id, url, keyChanged, isDefault, enabled, builtin = isBuiltin)
    }

    private fun read() = launch {
        val accountResult = accounts.list()
        checkCurrent()
        val nodeResult = nodes.list()
        checkCurrent()
        val accountRows = (accountResult as? ClientResult.Ready)?.value
        val nodeRows = (nodeResult as? ClientResult.Ready)?.value
        savedNodes = nodeRows ?: emptyList()
        val selected = local.value.selectedNode?.takeIf { sel ->
            savedNodes.any { it.id == sel.id && it.enabled && !it.keyChanged }
        } ?: preferredSavedNode()?.item()
        local.update {
            it.copy(
                accounts = accountRows?.accounts?.map { row ->
                    AccountItem(
                        // The list reads an app-locked account's name from core; without one the name this
                        // process last read stands in, else the screen shows "Account" (never the id).
                        row.id, row.label ?: accounts.knownLabel(row.id).orEmpty(),
                        when (row.state) {
                            "unlocked" -> uiText(R.string.ui_unlocked)
                            "locked" -> uiText(R.string.ui_locked)
                            else -> uiText(R.string.ui_account_unavailable)
                        },
                        row.unlocked,
                        active = row.unlocked && row.id == accountRows.activeId
                    )
                }?.toPersistentList() ?: kotlinx.collections.immutable.persistentListOf(),
                nodes = savedNodes.map { row -> row.item() }.toPersistentList(),
                builtinNodes = unsavedBuiltins(),
                selectedNode = selected,
                accountsLoaded = accountRows != null,
                nodesLoaded = nodeRows != null,
                // With accounts listed the node list is not needed here; core refuses it while its active account is
                // held by an app lock (after a cold start), which is not a failure of this page.
                notice = accountResult.notice() ?: nodeResult.notice().takeIf { accountRows?.accounts.isNullOrEmpty() }
            )
        }
    }

    /** Built-in nodes whose address is not among the saved nodes yet. */
    private fun unsavedBuiltins() = nodes.builtinNodes
        .filter { node -> savedNodes.none { it.url.trimEnd('/') == node.address.trimEnd('/') } }
        .map { BuiltinNodeItem(it.address, it.label) }
        .toPersistentList()

    private fun reviewAddress() {
        val preview = DiscoveryOriginParser.preview(local.value.address)
        if (preview == null) {
            local.update { it.copy(notice = OnboardingNotice(uiText(R.string.ui_enter_an_https_address_without_a_username_or))) }
            return
        }
        // Without an operator key only an https node is pinned (first connection); plain http needs the key.
        if (local.value.operatorKey.isBlank() && !preview.origin.startsWith("https://")) {
            local.update { it.copy(notice = OnboardingNotice(uiText(R.string.ui_use_an_https_address))) }
            return
        }
        candidate = null
        local.update { it.copy(page = OnboardingPage.CONFIRM, normalizedOrigin = preview.origin, identity = null, notice = null) }
    }
    private fun discover() {
        if (local.value.page != OnboardingPage.CONFIRM) return
        val address = local.value.normalizedOrigin ?: return
        val operatorKey = local.value.operatorKey
        candidate = null
        local.update { it.copy(page = OnboardingPage.CHECKING, identity = null) }
        launch {
            val result = nodes.discover(address)
            checkCurrent()
            when (result) {
                is ClientResult.Ready -> {
                    if (operatorKey.isNotBlank() && result.value.node.publicKey != operatorKey) {
                        local.update {
                            it.copy(
                                page = OnboardingPage.ADDRESS,
                                identity = null,
                                operatorKeyIssue = OperatorKeyIssue.MISMATCH
                            )
                        }
                        return@launch
                    }
                    candidate = result.value
                    local.update {
                        it.copy(
                            page = if (result.value.node.keyChanged) OnboardingPage.IDENTITY_CHANGED else OnboardingPage.IDENTITY,
                            identity = IdentityFacts(
                                result.value.node.id,
                                result.value.node.url,
                                result.value.fingerprint,
                                result.value.node.keyChanged,
                                alreadyTrusted = alreadyTrusted(result.value, operatorKey)
                            ),
                            notice = null
                        )
                    }
                }
                else -> {
                    local.update { it.copy(page = OnboardingPage.CONNECTION_FAILED) }
                    failure(result)
                }
            }
        }
    }

    /**
     * A node already pinned with this very key is shown as trusted: nothing to confirm. The reply decides first (the SDK keeps
     * the stored non-TOFU pin of a same-key node in it), then the saved list. A TOFU pin does not count when the person enters
     * the operator key, so the key can still be upgraded to an operator pin.
     */
    private fun alreadyTrusted(found: DiscoveredNode, operatorKey: String): Boolean {
        if (found.node.keyChanged) return false
        val stored = found.node.pinSource
        if (stored != null && stored != "tofu") return true
        val saved = savedNodes.find { it.id == found.node.id && it.publicKey == found.node.publicKey } ?: return false
        return operatorKey.isBlank() || saved.pinSource != "tofu"
    }
    private fun confirm() {
        val current = candidate ?: return
        val key = local.value.operatorKey
        if (key.isNotBlank() && current.node.publicKey != key) return
        // A changed key is only trusted through the matching operator key.
        if (current.node.keyChanged && key.isBlank()) return
        if (key.isBlank() && !current.node.url.startsWith("https://")) return
        local.update { it.copy(page = OnboardingPage.SAVING) }
        launch {
            val result = nodes.confirm(current, key)
            checkCurrent()
            when (result) {
                is ClientResult.Ready -> {
                    candidate = null
                    val selectedAsDefault = savedNodes.none { it.isDefault } &&
                        nodes.select(current.node.id) is ClientResult.Ready
                    checkCurrent()
                    val saved = current.node.copy(
                        isDefault = current.node.isDefault || selectedAsDefault,
                        keyChanged = false,
                        pinSource = if (key.isBlank()) "tofu" else "operator"
                    )
                    savedNodes = savedNodes.filterNot { it.id == saved.id } + saved
                    local.update {
                        it.copy(
                            page = OnboardingPage.SAVED,
                            identity = null,
                            selectedNode = saved.item(),
                            nodes = savedNodes.map { row -> row.item() }.toPersistentList(),
                            builtinNodes = unsavedBuiltins(),
                            nodesLoaded = false
                        )
                    }
                }
                else -> {
                    candidate = null
                    local.update { it.copy(page = OnboardingPage.SAVE_FAILED, identity = null) }
                    failure(result)
                }
            }
        }
    }
    private fun page(page: OnboardingPage) {
        if (page == OnboardingPage.PHRASE || page == OnboardingPage.CHALLENGE ||
            page == OnboardingPage.PROTECT || page == OnboardingPage.CREATED
        ) {
            return
        }
        if (page != OnboardingPage.LOCAL_UNLOCK) pendingUnlock = null
        val selectable = setOf(
            OnboardingPage.START,
            OnboardingPage.CONTINUE,
            OnboardingPage.CONNECTION,
            OnboardingPage.ADDRESS,
            OnboardingPage.RESUME,
            OnboardingPage.REPAIR,
            OnboardingPage.WELCOME,
            OnboardingPage.CREATE,
            OnboardingPage.PAIR,
            OnboardingPage.RECOVER,
            OnboardingPage.DELETE_WITH_RECOVERY
        )
        if (page !in selectable && page != OnboardingPage.LOCAL_UNLOCK) return
        joinPoll?.cancel()
        joinAccountId = null
        joinState = null
        candidate = null
        local.update {
            it.copy(
                page = page,
                identity = null,
                normalizedOrigin = null,
                notice = null,
                recovery = null,
                pairing = JoinPairingState()
            )
        }
        val refreshPages = setOf(
            OnboardingPage.CONNECTION,
            OnboardingPage.WELCOME,
            OnboardingPage.RESUME,
            OnboardingPage.PAIR,
            OnboardingPage.RECOVER
        )
        if (page in refreshPages) {
            read()
        }
    }

    /** Draws one recovery word into the caller and never copies it into screen state. */
    fun drawPhrase(index: Int, block: (CharArray) -> Unit) {
        phrase?.draw(index, block)
    }

    /** Draws one shuffled candidate verification word into the caller without copying it into screen state. */
    fun drawChallengeChip(index: Int, block: (CharArray) -> Unit) {
        val word = challengePool?.getOrNull(index) ?: return
        block(word)
    }

    private fun canUnlockWithBiometrics(accountId: String?): Boolean = !accountId.isNullOrBlank() &&
        biometrics.availability() == BiometricAvailability.AVAILABLE &&
        biometrics.isEnrolledForAccount(accountId)

    private fun submitUnlock(action: OnboardingAction.SubmitUnlock) {
        val id = pendingUnlock
        val code = action.code.snapshot()
        action.code.clear()
        val incomplete = !AccountCode.complete(code)
        if (local.value.page != OnboardingPage.LOCAL_UNLOCK || id.isNullOrEmpty() || incomplete || local.value.unlockWaitSecs > 0L) {
            code.fill('\u0000')
            if (local.value.page == OnboardingPage.LOCAL_UNLOCK && incomplete) {
                local.update { it.copy(notice = OnboardingNotice(uiText(R.string.ui_enter_the_account_code), clearsOnEdit = true)) }
            }
            return
        }
        launch {
            try {
                handleUnlockResult(id, accounts.unlock(id, code))
            } finally {
                code.fill('\u0000')
            }
        }
    }

    private fun unlockWithBiometrics(activity: androidx.fragment.app.FragmentActivity, copy: BiometricPromptCopy) {
        val id = pendingUnlock
        if (local.value.page != OnboardingPage.LOCAL_UNLOCK || id.isNullOrEmpty() || local.value.unlockWaitSecs > 0L) return
        launch {
            when (val unsealed = biometrics.unsealAccountCode(activity, id, copy)) {
                is BiometricUnsealResult.Unsealed -> {
                    try {
                        handleUnlockResult(id, accounts.unlock(id, unsealed.code))
                    } finally {
                        unsealed.code.fill('\u0000')
                    }
                }
                BiometricUnsealResult.Cancelled -> Unit
                BiometricUnsealResult.Invalidated -> {
                    checkCurrent()
                    local.update {
                        it.copy(
                            unlockBiometricAvailable = false,
                            notice = OnboardingNotice(uiText(R.string.ui_biometric_invalidated))
                        )
                    }
                }
                BiometricUnsealResult.Unavailable -> {
                    checkCurrent()
                    local.update {
                        it.copy(
                            unlockBiometricAvailable = false,
                            notice = OnboardingNotice(uiText(R.string.ui_biometric_unavailable))
                        )
                    }
                }
                BiometricUnsealResult.Failed -> {
                    checkCurrent()
                    local.update { it.copy(notice = OnboardingNotice(uiText(R.string.ui_biometric_failed))) }
                }
            }
        }
    }

    private suspend fun handleUnlockResult(id: String, result: ClientResult<Unit>) {
        when (result) {
            is ClientResult.Ready -> {
                pendingUnlock = null
                session.recheckAppLock()
                checkCurrent()
                channel.send(OnboardingEvent.AccountSelected(id))
            }
            else -> {
                failure(result, unlock = true)
                val problem = (result as? ClientResult.Failed)?.problem
                val refusal = problem?.accountCodeRefusal()
                if (refusal == AccountCodeRefusal.WRONG_CODE) {
                    // The lock family's one wrong-code sentence, as on the cover.
                    local.update { it.copy(notice = OnboardingNotice(wrongCodeText(), clearsOnEdit = true)) }
                }
                if (refusal == AccountCodeRefusal.RETRY_LATER) {
                    problem.retryAfterSecs?.takeIf { it > 0L }?.let(::startUnlockWait)
                }
                if (refusal == AccountCodeRefusal.ATTEMPTS_EXHAUSTED || refusal == AccountCodeRefusal.DEVICE_UNLOCK_UNAVAILABLE) {
                    local.update { it.copy(recoverAccountId = id) }
                } else if (refusal == null && local.value.accounts.any { it.id == id && !it.unlocked }) {
                    // Not a code refusal: the SDK cannot open this account (for example a failed restore). The
                    // typed reason is in the notice; the account and its local data may be removed from the phone.
                    local.update { it.copy(forgetAccountId = id) }
                }
            }
        }
    }

    private fun fillRecoveryFromPasswordManager(activity: android.app.Activity, target: ErasableBuffer) {
        if (local.value.page != OnboardingPage.RECOVER || local.value.recovery == null) return
        launch {
            when (val loaded = credentials.loadRecoveryPhrase(activity)) {
                is CredentialLoadResult.Loaded -> {
                    checkCurrent()
                    target.replace(loaded.phrase)
                    local.update { it.copy(notice = null) }
                }
                CredentialLoadResult.Cancelled -> Unit
                CredentialLoadResult.NoCredential -> {
                    checkCurrent()
                    local.update { it.copy(notice = OnboardingNotice(uiText(R.string.ui_password_manager_none_found))) }
                }
                CredentialLoadResult.Unavailable -> {
                    checkCurrent()
                    local.update {
                        it.copy(
                            credentialStoreAvailable = false,
                            notice = OnboardingNotice(uiText(R.string.ui_password_manager_unavailable))
                        )
                    }
                }
                CredentialLoadResult.Failed -> {
                    checkCurrent()
                    local.update { it.copy(notice = OnboardingNotice(uiText(R.string.ui_password_manager_load_failed))) }
                }
            }
        }
    }

    /**
     * Counts the code page's throttle wait down each second, as the cover does: the status line shows the wait and the code
     * field and Unlock stay disabled until it ends. It ends early when the page changes.
     */
    private fun startUnlockWait(secs: Long) {
        unlockWait?.cancel()
        val deadline = System.nanoTime() + secs * 1_000_000_000L
        local.update { it.copy(notice = null, unlockWaitStarts = it.unlockWaitStarts + 1) }
        unlockWait = viewModelScope.launch {
            while (local.value.page == OnboardingPage.LOCAL_UNLOCK) {
                val left = (deadline - System.nanoTime()).coerceAtLeast(0L)
                val shown = (left + 999_999_999L) / 1_000_000_000L
                local.update { it.copy(unlockWaitSecs = shown) }
                if (shown == 0L) return@launch
                delay(1_000L)
            }
            local.update { it.copy(unlockWaitSecs = 0L) }
        }
    }

    private fun forgetAccount(accountId: String) {
        if (local.value.forgetAccountId != accountId) return
        launch {
            // Read before the call: a removed account leaves the name memory.
            val name = accounts.knownLabel(accountId)
            when (val result = accounts.removeLocal(accountId)) {
                is ClientResult.Ready -> {
                    accounts.announceRemoved(name)
                    checkCurrent()
                    pendingUnlock = null
                    requestedUnlock = ""
                    local.update {
                        it.copy(
                            page = OnboardingPage.START,
                            unlockAccountId = null,
                            forgetAccountId = null,
                            recoverAccountId = null,
                            notice = null
                        )
                    }
                    read()
                }
                else -> failure(result)
            }
        }
    }

    /**
     * Opens the recovery-phrase restore of [accountId], the locked account the lock cover names. It needs no list entry:
     * the cover has no account list, and the id comes from the session's lock state.
     */
    fun requestRecovery(accountId: String) {
        requestedRecover = true
        beginRecover(accountId, listed = false)
    }

    /** Ends an open recovery without the user's back action: its facts are cleared and the core recover session is cancelled. */
    fun cancelRecovery() {
        if (local.value.recovery == null) return
        work?.cancel()
        ticket++
        local.update { it.copy(recovery = null, busy = false, notice = null) }
        viewModelScope.launch { ceremony.cancelRecover() }
    }

    private fun submitRecoveryDelete(action: OnboardingAction.SubmitRecoveryDelete) {
        val phraseChars = action.phrase.snapshot()
        action.phrase.clear()
        val chosenNode = local.value.recoveryDeleteNodeId
            ?: local.value.nodes.firstOrNull { it.isDefault }?.id
            ?: local.value.nodes.firstOrNull()?.id
        if (chosenNode.isNullOrBlank()) {
            phraseChars.fill('\u0000')
            local.update { it.copy(notice = OnboardingNotice(uiText(R.string.ui_delete_recovery_need_node))) }
            return
        }
        if (phraseChars.all { it.isWhitespace() }) {
            phraseChars.fill('\u0000')
            local.update { it.copy(notice = OnboardingNotice(uiText(R.string.ui_delete_recovery_phrase_empty))) }
            return
        }
        launch {
            try {
                when (val result = accounts.deleteAccountWithRecovery(chosenNode, phraseChars)) {
                    is ClientResult.Ready -> {
                        checkCurrent()
                        local.update { it.copy(recoveryDeleteDone = true, notice = null) }
                    }
                    else -> failure(result)
                }
            } finally {
                phraseChars.fill('\u0000')
            }
        }
    }

    private fun beginRecover(accountId: String, listed: Boolean = true) {
        if (listed && local.value.accounts.none { it.id == accountId }) return
        launch {
            when (val result = ceremony.beginRecover(accountId)) {
                is ClientResult.Ready -> {
                    checkCurrent()
                    pendingUnlock = null
                    local.update {
                        it.copy(
                            page = OnboardingPage.RECOVER,
                            recovery = RecoveryFacts(result.value.accountId, result.value.anchor),
                            recoverAccountId = null,
                            notice = null
                        )
                    }
                }
                else -> failure(result)
            }
        }
    }

    private fun confirmRecover(action: OnboardingAction.ConfirmRecover) {
        val facts = local.value.recovery
        val phraseChars = action.phrase.snapshot()
        val code = action.code.snapshot()
        action.phrase.clear()
        action.code.clear()
        if (facts == null || phraseChars.all { it.isWhitespace() } || !AccountCode.complete(code)) {
            phraseChars.fill('\u0000')
            code.fill('\u0000')
            if (facts != null) local.update { it.copy(notice = OnboardingNotice(uiText(R.string.ui_enter_the_phrase_and_code))) }
            return
        }
        launch {
            when (val result = ceremony.confirmRecover(phraseChars, code, facts.anchor)) {
                is ClientResult.Ready -> {
                    checkCurrent()
                    local.update { it.copy(recovery = null) }
                    channel.send(OnboardingEvent.AccountSelected(result.value))
                }
                else -> {
                    val refusal = (result as? ClientResult.Failed)?.problem?.accountCodeRefusal()
                    if (refusal == AccountCodeRefusal.RECOVERY_PHRASE_MISMATCH) {
                        checkCurrent()
                        local.update { state ->
                            state.copy(notice = OnboardingNotice(mismatchText(state, facts.accountId), accountId = facts.accountId))
                        }
                        when (val restarted = ceremony.beginRecover(facts.accountId)) {
                            is ClientResult.Ready -> {
                                checkCurrent()
                                local.update {
                                    it.copy(
                                        page = OnboardingPage.RECOVER,
                                        recovery = RecoveryFacts(restarted.value.accountId, restarted.value.anchor)
                                    )
                                }
                            }
                            else -> {
                                local.update { it.copy(recovery = null) }
                                failure(restarted)
                            }
                        }
                        channel.send(OnboardingEvent.RecoveryRefused(refusal))
                    } else {
                        local.update { it.copy(recovery = null) }
                        failure(result)
                        if (refusal != null && refusal.recoveryOnly()) {
                            local.update { it.copy(notice = OnboardingNotice(codeText(refusal, null))) }
                        }
                        // The refusal names the account it was about: the chooser draws it under that account's row.
                        local.update { state ->
                            state.copy(notice = state.notice?.copy(accountId = facts.accountId))
                        }
                        channel.send(OnboardingEvent.RecoveryRefused(refusal))
                    }
                }
            }
        }
    }

    private fun submitJoinPairing(action: OnboardingAction.SubmitJoinPairing) {
        val tokenChars = action.token.snapshot()
        val codeChars = action.code.snapshot()
        val repeatChars = action.codeRepeat?.snapshot()
        action.token.clear()
        action.code.clear()
        action.codeRepeat?.clear()
        if (local.value.page != OnboardingPage.PAIR) {
            tokenChars.fill('\u0000')
            codeChars.fill('\u0000')
            repeatChars?.fill('\u0000')
            return
        }
        if (repeatChars != null) {
            val matched = constantTimeEquals(codeChars, repeatChars)
            repeatChars.fill('\u0000')
            if (!matched) {
                tokenChars.fill('\u0000')
                codeChars.fill('\u0000')
                local.update { it.copy(notice = OnboardingNotice(uiText(R.string.backup_code_mismatch))) }
                return
            }
        }
        if (tokenChars.all { it.isWhitespace() } || !AccountCode.complete(codeChars)) {
            tokenChars.fill('\u0000')
            codeChars.fill('\u0000')
            local.update { it.copy(notice = OnboardingNotice(uiText(R.string.ui_pair_enter_token_and_code))) }
            return
        }
        AccountCode.newCodeRefusal(codeChars)?.let { refusal ->
            tokenChars.fill('\u0000')
            codeChars.fill('\u0000')
            local.update { it.copy(notice = OnboardingNotice(codeText(refusal, null))) }
            return
        }
        val label = action.displayName.trim().ifBlank { defaultPairingDeviceName(android.os.Build.MANUFACTURER, android.os.Build.MODEL) }
        joinPoll?.cancel()
        launch {
            try {
                when (val result = security.joinPairing(tokenChars, codeChars, label)) {
                    is ClientResult.Ready -> {
                        checkCurrent()
                        val joined = result.value
                        joinAccountId = joined.accountId
                        joinState = joined.state
                        applyJoinState(joined.accountId, joined.state)
                        if (!joined.state.phase.terminal) startJoinPolling(joined.accountId)
                    }
                    else -> failure(result)
                }
            } finally {
                tokenChars.fill('\u0000')
                codeChars.fill('\u0000')
            }
        }
        work?.invokeOnCompletion {
            tokenChars.fill('\u0000')
            codeChars.fill('\u0000')
        }
    }

    private fun confirmJoinSas(match: Boolean) {
        val accountId = joinAccountId ?: return
        val current = joinState?.takeIf { it.phase == PairingPhase.SAS_PENDING } ?: return
        joinPoll?.cancel()
        launch {
            when (val result = security.confirmPairing(accountId, current, match)) {
                is ClientResult.Ready -> {
                    checkCurrent()
                    joinState = result.value
                    applyJoinState(accountId, result.value)
                    if (!result.value.phase.terminal) startJoinPolling(accountId)
                }
                else -> {
                    failure(result)
                    startJoinPolling(accountId)
                }
            }
        }
    }

    private fun cancelJoinPairing() {
        val current = joinState
        if (current != null && current.phase in JOIN_FINALIZING_PHASES) return
        joinPoll?.cancel()
        val accountId = joinAccountId
        joinAccountId = null
        joinState = null
        local.update { it.copy(pairing = JoinPairingState(), notice = null) }
        if (accountId != null && current != null && !current.phase.terminal) {
            viewModelScope.launch {
                security.cancelPairing(accountId, current.operationId, current.generation)
            }
        }
    }

    private fun startJoinPolling(accountId: String) {
        joinPoll?.cancel()
        val generation = session.status.value.generation
        val expected = ticket
        joinPoll = viewModelScope.launch {
            while (isActive) {
                delay(pairingPollIntervalMs)
                val status = session.status.value
                if (status.phase != ClientPhase.OPEN || status.generation != generation || ticket != expected) return@launch
                val current = joinState ?: return@launch
                if (current.phase.terminal) return@launch
                when (val polled = security.pairingStatus(accountId, current.operationId, current.generation)) {
                    is ClientResult.Ready -> {
                        if (ticket != expected) return@launch
                        joinState = polled.value
                        applyJoinState(accountId, polled.value)
                        if (polled.value.phase.terminal) return@launch
                    }
                    is ClientResult.Failed -> {
                        if (polled.problem.statusName == PairingWireResult.NOT_FOUND) {
                            local.update {
                                it.copy(
                                    pairing = it.pairing.copy(
                                        step = JoinPairingStep.ENDED,
                                        result = uiText(R.string.ui_pair_ended_body)
                                    )
                                )
                            }
                            return@launch
                        }
                    }
                    is ClientResult.Unavailable -> return@launch
                }
            }
        }
    }

    private fun applyJoinState(accountId: String, state: PairingState) {
        val step = when {
            state.phase == PairingPhase.COMPLETED -> JoinPairingStep.COMPLETED
            state.phase.terminal -> JoinPairingStep.ENDED
            state.phase == PairingPhase.SAS_PENDING && state.emojiIndices != null -> JoinPairingStep.COMPARE
            state.phase in JOIN_COMPLETING_PHASES -> JoinPairingStep.COMPLETING
            else -> JoinPairingStep.WAITING
        }
        val phaseText = when (state.phase) {
            PairingPhase.INVITED, PairingPhase.COMMITMENTS, PairingPhase.REVEALED -> uiText(R.string.ui_pair_phase_connecting)
            PairingPhase.SAS_PENDING -> uiText(R.string.ui_pair_compare_body)
            PairingPhase.MUTUALLY_CONFIRMED, PairingPhase.PROPOSAL_PENDING -> uiText(R.string.ui_pair_phase_waiting_approval)
            PairingPhase.PREPARED, PairingPhase.SUBMITTED, PairingPhase.ACKNOWLEDGED, PairingPhase.LOCALLY_INSTALLED ->
                uiText(R.string.ui_pair_phase_finishing)
            PairingPhase.COMPLETED -> uiText(R.string.ui_pair_completed_body)
            PairingPhase.CANCELLED -> uiText(R.string.ui_pair_result_cancelled)
            PairingPhase.EXPIRED -> uiText(R.string.ui_pair_result_expired)
            PairingPhase.REJECTED -> uiText(R.string.ui_pair_result_rejected)
        }
        val terminalResult = if (state.phase.terminal && state.phase != PairingPhase.COMPLETED) {
            when (state.result) {
                PairingWireResult.SAS_MISMATCH -> uiText(R.string.ui_pair_result_sas_mismatch)
                PairingWireResult.EXPIRED -> uiText(R.string.ui_pair_result_expired)
                else -> phaseText
            }
        } else {
            null
        }
        local.update {
            it.copy(
                notice = null,
                pairing = JoinPairingState(
                    step = step,
                    accountId = accountId,
                    peerName = state.peerName,
                    emoji = (state.emojiIndices ?: emptyList()).toPersistentList(),
                    phase = phaseText,
                    result = terminalResult,
                    canCancel = !state.phase.terminal && state.phase !in JOIN_FINALIZING_PHASES
                )
            )
        }
    }

    private fun preferredSavedNode(): SavedNode? = savedNodes.firstOrNull { it.isDefault && it.enabled && !it.keyChanged }
        ?: savedNodes.firstOrNull { it.enabled && !it.keyChanged }

    private fun resolveCreateNodeId(): String? = local.value.selectedNode?.takeIf { it.enabled && !it.keyChanged }?.id
        ?: preferredSavedNode()?.id

    /**
     * Discovers, verifies the factory operator pin, confirms, and selects a built-in node when the user
     * enters account creation directly from the Official Node gateway screen without visiting node setup first.
     */
    private suspend fun ensureBuiltinNode(builtin: BuiltinNode): String? {
        val discovered = when (val result = nodes.discover(builtin.address)) {
            is ClientResult.Ready -> result.value
            else -> {
                checkCurrent()
                failure(result)
                return null
            }
        }
        checkCurrent()
        if (builtin.pin.isNotBlank() && discovered.node.publicKey != builtin.pin) {
            local.update {
                it.copy(
                    page = OnboardingPage.ADDRESS,
                    address = builtin.address,
                    operatorKey = builtin.pin,
                    operatorKeyIssue = OperatorKeyIssue.MISMATCH
                )
            }
            return null
        }
        if (builtin.pin.isBlank() && (discovered.node.keyChanged || !discovered.node.url.startsWith("https://"))) {
            local.update {
                it.copy(
                    page = OnboardingPage.ADDRESS,
                    address = builtin.address,
                    operatorKey = "",
                    operatorKeyIssue = null
                )
            }
            return null
        }
        val confirmed = nodes.confirm(discovered, builtin.pin)
        checkCurrent()
        if (confirmed !is ClientResult.Ready) {
            failure(confirmed)
            return null
        }
        val selected = nodes.select(discovered.node.id) is ClientResult.Ready
        checkCurrent()
        val saved = discovered.node.copy(
            isDefault = discovered.node.isDefault || selected,
            keyChanged = false,
            pinSource = if (builtin.pin.isBlank()) "tofu" else "operator"
        )
        savedNodes = savedNodes.filterNot { it.id == saved.id } + saved
        local.update {
            it.copy(
                nodes = savedNodes.map { row -> row.item() }.toPersistentList(),
                builtinNodes = unsavedBuiltins(),
                nodesLoaded = true,
                selectedNode = saved.item()
            )
        }
        return saved.id
    }

    private fun beginCreate() {
        val name = local.value.displayName.trim()
        if (name.isEmpty()) return
        launch {
            var nodeId = resolveCreateNodeId()
            if (nodeId == null && !local.value.nodesLoaded) {
                val refreshed = nodes.list()
                checkCurrent()
                if (refreshed is ClientResult.Ready) {
                    savedNodes = refreshed.value
                    local.update {
                        it.copy(
                            nodes = savedNodes.map { row -> row.item() }.toPersistentList(),
                            builtinNodes = unsavedBuiltins(),
                            nodesLoaded = true,
                            selectedNode = preferredSavedNode()?.item() ?: it.selectedNode
                        )
                    }
                    nodeId = resolveCreateNodeId()
                }
            }
            if (nodeId == null) {
                val builtin = nodes.builtinNodes.firstOrNull()
                if (builtin != null) {
                    nodeId = ensureBuiltinNode(builtin) ?: return@launch
                }
            }
            when (val pending = ceremony.beginCreate(name, nodeId)) {
                is ClientResult.Ready -> when (val shown = ceremony.showPhrase()) {
                    is ClientResult.Ready -> {
                        var adopted = false
                        try {
                            checkCurrent()
                            eraseChallengeBuffers()
                            phrase = shown.value
                            adopted = true
                            local.update {
                                it.copy(
                                    page = OnboardingPage.PHRASE,
                                    phraseSlots = shown.value.length,
                                    phraseRevealed = false,
                                    phraseSavedToPasswordManager = false,
                                    protectCeremonyExpired = false,
                                    credentialStoreAvailable = credentials.isSupported,
                                    biometricAvailable = biometrics.availability() == BiometricAvailability.AVAILABLE,
                                    challengePositions = persistentListOf(),
                                    challengeChipCount = 0,
                                    challengeSelectedChips = persistentListOf(),
                                    challengeMismatchedSlots = persistentSetOf(),
                                    notice = null
                                )
                            }
                        } finally {
                            if (!adopted) shown.value.close()
                        }
                    }
                    else -> {
                        ceremony.cancel()
                        failure(shown)
                    }
                }
                else -> failure(pending)
            }
        }
    }

    private fun hidePhrase() {
        launch {
            val snapshot = snapshotPhraseWords(phrase)
            phrase?.close()
            phrase = null
            local.update { it.copy(phraseSlots = 0, phraseRevealed = false, phraseSavedToPasswordManager = false) }
            try {
                when (val result = ceremony.challenge()) {
                    is ClientResult.Ready -> {
                        checkCurrent()
                        val positions = result.value
                        val poolAndTargets = buildShuffledChallengePool(snapshot, positions, secureRandom)
                        challengePool?.forEach { it.fill('\u0000') }
                        challengePool = poolAndTargets?.first
                        challengeTargets = poolAndTargets?.second
                        val chipCount = challengePool?.size ?: 0
                        local.update {
                            it.copy(
                                page = OnboardingPage.CHALLENGE,
                                challengePositions = positions.toList().toPersistentList(),
                                challengeChipCount = chipCount,
                                challengeSelectedChips = if (chipCount > 0) {
                                    List<Int?>(positions.size) { null }.toPersistentList()
                                } else {
                                    persistentListOf()
                                },
                                challengeMismatchedSlots = persistentSetOf(),
                                notice = null
                            )
                        }
                    }
                    else -> failure(result)
                }
            } finally {
                snapshot.forEach { it.fill('\u0000') }
            }
        }
    }

    private fun savePhraseToPasswordManager(activity: android.app.Activity) {
        val currentPhrase = phrase ?: return
        if (local.value.page != OnboardingPage.PHRASE) return
        val nodeUrl = local.value.selectedNode?.url ?: savedNodes.firstOrNull { it.isDefault }?.url
        val credentialId = SystemCredentialStore.credentialId(local.value.displayName, nodeUrl)
        launch {
            val joined = joinPhraseChars(currentPhrase)
            awaitingSystemPrompt = true
            val saved = try {
                SystemPromptGuard.withActivePrompt {
                    credentials.saveRecoveryPhrase(activity, credentialId, joined)
                }
            } finally {
                awaitingSystemPrompt = false
                joined.fill('\u0000')
            }
            if (session.status.value.phase == ClientPhase.OPEN && session.status.value.suspended) {
                session.foreground()
            }
            checkCurrent()
            when (saved) {
                CredentialSaveResult.Saved -> {
                    val snapshot = snapshotPhraseWords(phrase)
                    phrase?.close()
                    phrase = null
                    local.update { it.copy(phraseSlots = 0, phraseRevealed = false) }
                    try {
                        when (val result = ceremony.challenge()) {
                            is ClientResult.Ready -> {
                                checkCurrent()
                                val positions = result.value
                                val extracted = extractTargetWords(snapshot, positions)
                                if (extracted == null) {
                                    local.update {
                                        it.copy(notice = OnboardingNotice(uiText(R.string.ui_this_setup_operation_is_unavailable)))
                                    }
                                    return@launch
                                }
                                verifiedWords?.forEach { it.fill('\u0000') }
                                verifiedWords = extracted
                                local.update {
                                    it.copy(
                                        page = OnboardingPage.PROTECT,
                                        phraseSavedToPasswordManager = true,
                                        protectCeremonyExpired = false,
                                        challengePositions = positions.toList().toPersistentList(),
                                        challengeChipCount = 0,
                                        challengeSelectedChips = persistentListOf(),
                                        challengeMismatchedSlots = persistentSetOf(),
                                        biometricAvailable = biometrics.availability() == BiometricAvailability.AVAILABLE,
                                        notice = null
                                    )
                                }
                            }
                            else -> failure(result)
                        }
                    } finally {
                        snapshot.forEach { it.fill('\u0000') }
                    }
                }
                CredentialSaveResult.Cancelled -> Unit
                CredentialSaveResult.Unavailable -> {
                    local.update {
                        it.copy(
                            credentialStoreAvailable = false,
                            notice = OnboardingNotice(uiText(R.string.ui_password_manager_unavailable))
                        )
                    }
                }
                CredentialSaveResult.Failed -> {
                    local.update {
                        it.copy(notice = OnboardingNotice(uiText(R.string.ui_password_manager_save_failed)))
                    }
                }
            }
        }
    }

    private fun selectChallengeChip(chipIndex: Int) {
        val current = local.value
        if (current.page != OnboardingPage.CHALLENGE || chipIndex !in 0 until current.challengeChipCount) return
        val slots = current.challengeSelectedChips.toMutableList()
        if (slots.size != current.challengePositions.size) return
        val existingSlot = slots.indexOf(chipIndex)
        if (existingSlot >= 0) {
            slots[existingSlot] = null
            local.update {
                it.copy(
                    challengeSelectedChips = slots.toPersistentList(),
                    challengeMismatchedSlots = (it.challengeMismatchedSlots - existingSlot).toPersistentSet(),
                    notice = null
                )
            }
            return
        }
        val emptySlot = slots.indexOfFirst { it == null }
        if (emptySlot < 0) return
        slots[emptySlot] = chipIndex
        local.update {
            it.copy(
                challengeSelectedChips = slots.toPersistentList(),
                challengeMismatchedSlots = (it.challengeMismatchedSlots - emptySlot).toPersistentSet(),
                notice = null
            )
        }
    }

    private fun clearChallengeSlot(slotIndex: Int) {
        val current = local.value
        if (current.page != OnboardingPage.CHALLENGE || slotIndex !in current.challengeSelectedChips.indices) return
        val slots = current.challengeSelectedChips.toMutableList()
        slots[slotIndex] = null
        local.update {
            it.copy(
                challengeSelectedChips = slots.toPersistentList(),
                challengeMismatchedSlots = (it.challengeMismatchedSlots - slotIndex).toPersistentSet(),
                notice = null
            )
        }
    }

    private fun verifyChallengeWords() {
        val current = local.value
        if (current.page != OnboardingPage.CHALLENGE) return
        val pool = challengePool ?: return
        val targets = challengeTargets ?: return
        val selected = current.challengeSelectedChips
        if (selected.size != targets.size || selected.any { it == null }) {
            local.update { it.copy(notice = OnboardingNotice(uiText(R.string.ui_challenge_select_all_words))) }
            return
        }
        val mismatched = targets.indices.filter { slot -> selected[slot] != targets[slot] }.toSet()
        if (mismatched.isNotEmpty()) {
            // Pre-validate locally before Core's single-try confirm so mis-taps never burn the ceremony.
            local.update {
                it.copy(
                    challengeMismatchedSlots = mismatched.toPersistentSet(),
                    notice = OnboardingNotice(uiText(R.string.ui_challenge_word_mismatch))
                )
            }
            return
        }
        val extracted = Array(targets.size) { slot -> pool[targets[slot]].copyOf() }
        challengePool?.forEach { it.fill('\u0000') }
        challengePool = null
        challengeTargets?.fill(-1)
        challengeTargets = null
        verifiedWords?.forEach { it.fill('\u0000') }
        verifiedWords = extracted
        local.update {
            it.copy(
                page = OnboardingPage.PROTECT,
                phraseSavedToPasswordManager = false,
                protectCeremonyExpired = false,
                challengeChipCount = 0,
                challengeSelectedChips = persistentListOf(),
                challengeMismatchedSlots = persistentSetOf(),
                biometricAvailable = biometrics.availability() == BiometricAvailability.AVAILABLE,
                notice = null
            )
        }
    }

    private fun protectWithBiometrics(activity: androidx.fragment.app.FragmentActivity, copy: BiometricPromptCopy) {
        if (local.value.page != OnboardingPage.PROTECT || verifiedWords == null) return
        launch {
            awaitingSystemPrompt = true
            val prepared = try {
                SystemPromptGuard.withActivePrompt {
                    biometrics.prepareSealedCode(activity, copy)
                }
            } finally {
                awaitingSystemPrompt = false
            }
            if (session.status.value.phase == ClientPhase.OPEN && session.status.value.suspended) {
                session.foreground()
            }
            when (prepared) {
                is BiometricPrepareResult.Ready -> {
                    var committed = false
                    try {
                        val accountId = submitVerifiedCeremony(prepared.code)
                        if (accountId != null) {
                            prepared.seal.commit(accountId)
                            committed = true
                        }
                    } finally {
                        prepared.code.fill('\u0000')
                        if (!committed) prepared.seal.close()
                    }
                }
                BiometricPrepareResult.Cancelled -> Unit
                BiometricPrepareResult.Unavailable -> {
                    checkCurrent()
                    local.update {
                        it.copy(
                            biometricAvailable = false,
                            notice = OnboardingNotice(uiText(R.string.ui_biometric_unavailable))
                        )
                    }
                }
                BiometricPrepareResult.Failed -> {
                    checkCurrent()
                    local.update { it.copy(notice = OnboardingNotice(uiText(R.string.ui_biometric_failed))) }
                }
            }
        }
    }

    private fun protectWithAccountCode(action: OnboardingAction.ProtectWithAccountCode) {
        val code = action.code.snapshot()
        val repeat = action.repeat?.snapshot()
        action.code.clear()
        action.repeat?.clear()
        if (local.value.page != OnboardingPage.PROTECT || verifiedWords == null) {
            code.fill('\u0000')
            repeat?.fill('\u0000')
            return
        }
        if (repeat != null) {
            val matched = constantTimeEquals(code, repeat)
            repeat.fill('\u0000')
            if (!matched) {
                code.fill('\u0000')
                local.update { it.copy(notice = OnboardingNotice(uiText(R.string.backup_code_mismatch))) }
                return
            }
        }
        AccountCode.newCodeRefusal(code)?.let { refusal ->
            code.fill('\u0000')
            local.update { it.copy(notice = OnboardingNotice(codeText(refusal, null))) }
            return
        }
        launch {
            try {
                submitVerifiedCeremony(code)
            } finally {
                code.fill('\u0000')
            }
        }
    }

    private suspend fun submitVerifiedCeremony(code: CharArray): String? {
        val source = verifiedWords ?: return null
        val wordsCopy = Array(source.size) { source[it].copyOf() }
        val codeCopy = code.copyOf()
        local.update { it.copy(busyMessage = uiText(R.string.ui_encrypting_account_key)) }
        return try {
            when (val result = ceremony.confirm(wordsCopy, codeCopy)) {
                is ClientResult.Ready -> {
                    logConfirm("confirm.ready")
                    eraseChallengeBuffers()
                    try {
                        checkCurrent()
                        local.update {
                            it.copy(
                                page = OnboardingPage.CREATED,
                                createdAccountId = result.value,
                                createdNetworking = CreatedNetworking.CONNECTING,
                                challengePositions = persistentListOf(),
                                challengeChipCount = 0,
                                challengeSelectedChips = persistentListOf(),
                                challengeMismatchedSlots = persistentSetOf(),
                                notice = null
                            )
                        }
                        watchNetworking(result.value)
                        result.value
                    } catch (cancelled: CancellationException) {
                        unknownOutcome()
                        throw cancelled
                    }
                }
                is ClientResult.Failed -> {
                    val code = result.problem.code
                    val name = result.problem.statusName ?: "none"
                    val outcome = result.problem.outcome
                    logConfirm("confirm.failed.$code.$name.$outcome")
                    // Keep verifiedWords only if Core refused the code format itself before spending the ceremony.
                    val refusal = result.problem.accountCodeRefusal()
                    if (refusal != AccountCodeRefusal.NOT_SIX_DIGITS && refusal != AccountCodeRefusal.TRIVIAL_CODE) {
                        eraseChallengeBuffers()
                        local.update { it.copy(protectCeremonyExpired = true) }
                    }
                    record(result)
                    null
                }
                is ClientResult.Unavailable -> {
                    val reason = result.reason
                    logConfirm("confirm.unavailable.$reason")
                    eraseChallengeBuffers()
                    local.update { it.copy(protectCeremonyExpired = true) }
                    record(result)
                    null
                }
            }
        } catch (cancelled: CancellationException) {
            logConfirm("confirm.cancelled")
            throw cancelled
        } catch (error: Exception) {
            val kind = error.javaClass.simpleName
            logConfirm("confirm.thrown.$kind")
            eraseChallengeBuffers()
            local.update { it.copy(protectCeremonyExpired = true) }
            unknownOutcome()
            null
        } finally {
            wordsCopy.forEach { it.fill('\u0000') }
            codeCopy.fill('\u0000')
        }
    }

    private fun confirmChallenge(action: OnboardingAction.ConfirmChallenge) {
        launch {
            val words = Array(action.words.size) { action.words[it].snapshot() }
            val code = action.code.snapshot()
            try {
                val blank = words.size != 3 || words.any { it.isEmpty() || it.all(Char::isWhitespace) } || !AccountCode.complete(code)
                if (blank) {
                    val count = words.size
                    logConfirm("confirm.rejected.$count")
                    local.update {
                        it.copy(notice = OnboardingNotice(incompleteChallengeText(words, code)))
                    }
                } else {
                    local.update { it.copy(busyMessage = uiText(R.string.ui_encrypting_account_key)) }
                    when (val result = ceremony.confirm(words, code)) {
                        is ClientResult.Ready -> {
                            logConfirm("confirm.ready")
                            try {
                                checkCurrent()
                                local.update {
                                    it.copy(
                                        page = OnboardingPage.CREATED,
                                        createdAccountId = result.value,
                                        createdNetworking = CreatedNetworking.CONNECTING,
                                        challengePositions = kotlinx.collections.immutable.persistentListOf(),
                                        notice = null
                                    )
                                }
                                watchNetworking(result.value)
                            } catch (cancelled: CancellationException) {
                                unknownOutcome()
                                throw cancelled
                            }
                        }
                        is ClientResult.Failed -> {
                            val code = result.problem.code
                            val name = result.problem.statusName ?: "none"
                            val outcome = result.problem.outcome
                            logConfirm("confirm.failed.$code.$name.$outcome")
                            record(result)
                        }
                        is ClientResult.Unavailable -> {
                            val reason = result.reason
                            logConfirm("confirm.unavailable.$reason")
                            record(result)
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                logConfirm("confirm.cancelled")
                throw cancelled
            } catch (error: Exception) {
                val kind = error.javaClass.simpleName
                logConfirm("confirm.thrown.$kind")
                unknownOutcome()
            } finally {
                words.forEach { it.fill('\u0000') }
                code.fill('\u0000')
                action.words.forEach { it.clear() }
                action.code.clear()
            }
        }
    }

    /** A failed confirm writes its notice before the session fence. Success still has to pass the fence. */
    private fun record(result: ClientResult<*>) {
        local.update {
            it.copy(
                notice = result.notice() ?: OnboardingNotice(
                    uiText(R.string.ui_this_setup_operation_is_unavailable),
                    OnboardingNoticeKind.UNAVAILABLE
                )
            )
        }
    }

    private fun logConfirm(message: String) {
        confirmTrace.event(message)
    }

    private fun unknownOutcome() {
        local.update {
            it.copy(
                notice = OnboardingNotice(
                    uiText(R.string.ui_the_outcome_is_unknown_refresh_the_current_state),
                    OnboardingNoticeKind.UNKNOWN_OUTCOME
                )
            )
        }
    }

    /** Every completion is fenced by lifecycle generation as well as cancellation. */
    /**
     * Follows `account.status` while the completion step shows [account], so it states the real networking: a new
     * account starts pending and turns live once its node session is established. Without the status method the
     * line is left out rather than guessed.
     */
    private fun watchNetworking(account: String) {
        network?.cancel()
        val (attempts, interval) = networkWatch
        network = viewModelScope.launch {
            repeat(attempts) {
                when (val live = accounts.networkingLive(account)) {
                    is ClientResult.Ready -> if (live.value) {
                        publishNetworking(account, CreatedNetworking.LIVE)
                        return@launch
                    }
                    is ClientResult.Unavailable -> {
                        publishNetworking(account, null)
                        return@launch
                    }
                    is ClientResult.Failed -> Unit
                }
                delay(interval)
            }
            publishNetworking(account, CreatedNetworking.NOT_CONFIRMED)
        }
    }

    private fun publishNetworking(account: String, value: CreatedNetworking?) {
        local.update { if (it.createdAccountId == account && it.page == OnboardingPage.CREATED) it.copy(createdNetworking = value) else it }
    }

    private fun cancelChallengeAndLeave() {
        work?.cancel()
        ticket++
        candidate = null
        eraseChallengeBuffers()
        viewModelScope.launch { ceremony.cancel() }
        local.update {
            it.copy(
                page = if (requestedCreate) OnboardingPage.CREATE else OnboardingPage.START,
                busy = false,
                busyMessage = null,
                identity = null,
                normalizedOrigin = null,
                notice = null,
                phraseSlots = 0,
                phraseRevealed = false,
                phraseSavedToPasswordManager = false,
                protectCeremonyExpired = false,
                challengePositions = persistentListOf(),
                challengeChipCount = 0,
                challengeSelectedChips = persistentListOf(),
                challengeMismatchedSlots = persistentSetOf(),
                confirmCancelChallenge = false
            )
        }
    }

    private fun openLocalUnlock(id: String, fromList: Boolean, catalog: AccountCatalog? = null) {
        pendingUnlock = id
        unlockWait?.cancel()
        local.update { current ->
            val updatedAccounts = catalog?.accounts?.map { row ->
                AccountItem(
                    row.id,
                    row.label ?: accounts.knownLabel(row.id).orEmpty(),
                    when (row.state) {
                        "unlocked" -> uiText(R.string.ui_unlocked)
                        "locked" -> uiText(R.string.ui_locked)
                        else -> uiText(R.string.ui_account_unavailable)
                    },
                    row.unlocked,
                    active = row.unlocked && row.id == catalog.activeId
                )
            }?.toPersistentList() ?: current.accounts
            current.copy(
                page = OnboardingPage.LOCAL_UNLOCK,
                accounts = updatedAccounts,
                accountsLoaded = catalog != null || current.accountsLoaded,
                notice = null,
                unlockWaitSecs = 0L,
                unlockAccountId = id,
                unlockFromList = fromList,
                forgetAccountId = null,
                recoverAccountId = null,
                unlockBiometricAvailable = canUnlockWithBiometrics(id)
            )
        }
    }

    private fun continueIntoAccount(id: String, waitForAdoption: Boolean) {
        launch {
            var result = accounts.select(id)
            checkCurrent()
            if (result is ClientResult.Unavailable && waitForAdoption) {
                var attempts = 0
                while (result is ClientResult.Unavailable && attempts < ACCOUNT_ADOPT_ATTEMPTS) {
                    delay(accountSelectRetryMs)
                    checkCurrent()
                    result = accounts.select(id)
                    checkCurrent()
                    attempts++
                }
            }
            when (result) {
                is ClientResult.Ready -> {
                    session.recheckAppLock()
                    checkCurrent()
                    channel.send(OnboardingEvent.AccountCreated(id))
                }
                else -> {
                    val listed = (accounts.list() as? ClientResult.Ready)?.value
                    checkCurrent()
                    val locked = listed?.accounts?.firstOrNull { it.id == id && !it.unlocked }
                    if (locked != null) {
                        openLocalUnlock(id, fromList = false, catalog = listed)
                    } else {
                        failure(result)
                    }
                }
            }
        }
    }

    private fun launch(block: suspend () -> Unit) {
        work?.cancel()
        val expected = ++ticket
        val generation = session.status.value.generation
        local.update { it.copy(busy = true, busyMessage = null, notice = null) }
        work = viewModelScope.launch {
            try {
                operationGeneration = generation
                operationTicket = expected
                block()
                checkCurrent()
            } finally {
                if (expected == ticket) local.update { it.copy(busy = false, busyMessage = null) }
            }
        }
    }
    private suspend fun checkCurrent() {
        currentCoroutineContext().ensureActive()
        if (session.status.value.phase != ClientPhase.OPEN ||
            session.status.value.generation != operationGeneration || operationTicket != ticket
        ) {
            throw CancellationException(
                "retired session"
            )
        }
    }
    private suspend fun failure(result: ClientResult<*>, unlock: Boolean = false) {
        checkCurrent()
        local.update {
            it.copy(
                notice = result.notice(unlock) ?: OnboardingNotice(
                    uiText(
                        R.string.ui_this_setup_operation_is_unavailable
                    ),
                    OnboardingNoticeKind.UNAVAILABLE
                )
            )
        }
    }
}
private const val NETWORK_ATTEMPTS = 45
private const val NETWORK_INTERVAL_MS = 2_000L
private const val PAIRING_POLL_MS = 1_500L
private const val ACCOUNT_ADOPT_ATTEMPTS = 20
private const val ACCOUNT_ADOPT_RETRY_MS = 150L
private val JOIN_FINALIZING_PHASES = setOf(
    PairingPhase.PREPARED,
    PairingPhase.SUBMITTED,
    PairingPhase.ACKNOWLEDGED,
    PairingPhase.LOCALLY_INSTALLED
)
private val JOIN_COMPLETING_PHASES = setOf(
    PairingPhase.MUTUALLY_CONFIRMED,
    PairingPhase.PROPOSAL_PENDING
) + JOIN_FINALIZING_PHASES

/** Words missing: ask for everything; words present but a refused new code: say why. */
private fun incompleteChallengeText(words: Array<CharArray>, code: CharArray): UiText {
    val wordsReady = words.size == 3 && words.none { it.isEmpty() || it.all(Char::isWhitespace) }
    val refusal = if (wordsReady && code.isNotEmpty()) AccountCode.newCodeRefusal(code) else null
    return refusal?.let { codeText(it, null) } ?: uiText(R.string.ui_enter_the_recovery_words_and_the_account_code)
}

private fun AccountCodeRefusal.recoveryOnly() =
    this == AccountCodeRefusal.RECOVERY_PHRASE_MISMATCH || this == AccountCodeRefusal.RECOVERY_EXPIRED

/** The account-code refusals the SDK reports by name, as sentences. */
internal fun codeText(refusal: AccountCodeRefusal, retryAfterSecs: Long?): UiText = when (refusal) {
    AccountCodeRefusal.NOT_SIX_DIGITS, AccountCodeRefusal.CODE_REQUIRED -> uiText(R.string.ui_code_not_six_digits)
    AccountCodeRefusal.TRIVIAL_CODE -> uiText(R.string.ui_code_trivial)
    AccountCodeRefusal.WRONG_CODE -> uiText(R.string.ui_code_wrong)
    AccountCodeRefusal.RETRY_LATER -> UiText.Quantity(R.plurals.ui_code_retry_later, (retryAfterSecs ?: 0L).coerceAtLeast(0L).toULong())
    AccountCodeRefusal.ATTEMPTS_EXHAUSTED -> uiText(R.string.ui_code_attempts_exhausted)
    AccountCodeRefusal.DEVICE_UNLOCK_UNAVAILABLE -> uiText(R.string.ui_code_device_unlock_unavailable)
    // The sheet that asks for the code is the settings page only: the unlock path never sees this refusal.
    AccountCodeRefusal.REAUTH_REQUIRED -> uiText(R.string.app_lock_unlock_failed)
    AccountCodeRefusal.APP_LOCK_CHANGE_BUSY -> uiText(R.string.app_lock_change_busy)
    AccountCodeRefusal.RECOVERY_PHRASE_MISMATCH -> uiText(R.string.app_lock_phrase_wrong)
    AccountCodeRefusal.RECOVERY_EXPIRED -> uiText(R.string.app_lock_recovery_expired)
}

/** "The recovery phrase does not match Work (AbCd EfGh).": the refused account by its name or "Account", and its short id. */
private fun mismatchText(state: OnboardingState, accountId: String): UiText {
    val label = state.accounts.firstOrNull { it.id == accountId }?.label.orEmpty()
    val name = if (label.isBlank()) uiText(R.string.ui_account_name_fallback) else UiText.Untrusted(label)
    // The short id is one unit in the sentence: its groups never break across two lines.
    val short = shortAccountId(accountId).replace(' ', NO_BREAK_SPACE)
    return uiText(R.string.ui_recover_phrase_mismatch_named, name, UiText.Code(short))
}

private val NO_BREAK_SPACE = Char(0x00A0)

private fun ClientResult<*>.notice(unlock: Boolean = false): OnboardingNotice? = when (this) {
    is ClientResult.Ready -> null
    is ClientResult.Unavailable -> OnboardingNotice(
        when (reason) {
            UnavailableReason.CUSTODY_PROVIDER_REQUIRED -> uiText(R.string.ui_secure_setup_is_unavailable_no_phrase_or_account)
            else -> uiText(R.string.ui_this_action_is_not_available_in_this_version)
        },
        OnboardingNoticeKind.UNAVAILABLE
    )
    // The recovery refusals are named by the recovery confirmation itself: a creation ceremony reports the same statuses.
    is ClientResult.Failed -> problem.accountCodeRefusal()?.takeUnless { it.recoveryOnly() }?.let { refusal ->
        // A wrong code with core's attempts left reads as the lock pages' line with the count.
        val left = problem.codeAttemptsLeft?.takeIf { unlock && refusal == AccountCodeRefusal.WRONG_CODE && it > 0L }
        OnboardingNotice(if (left != null) wrongCodeText(left) else codeText(refusal, problem.retryAfterSecs))
    } ?: run {
        val name = problem.statusName
        val check = problem.check
        OnboardingNotice(
            when {
                problem.outcome == ClientOutcome.UNKNOWN ->
                    uiText(R.string.ui_the_outcome_is_unknown_refresh_the_current_state)
                else -> failureSentence(problem.code, name, check)
            },
            if (problem.outcome == ClientOutcome.UNKNOWN) OnboardingNoticeKind.UNKNOWN_OUTCOME else OnboardingNoticeKind.ERROR
        )
    }
}

private const val CHALLENGE_DECOY_COUNT = 9

private fun snapshotPhraseWords(phrase: RecoveryPhrase?): Array<CharArray> {
    if (phrase == null || phrase.length <= 0) return emptyArray()
    return Array(phrase.length) { index ->
        var copy = CharArray(0)
        phrase.draw(index) { chars -> copy = chars.copyOf() }
        copy
    }
}

private fun joinPhraseChars(phrase: RecoveryPhrase): CharArray {
    val words = snapshotPhraseWords(phrase)
    try {
        if (words.isEmpty()) return CharArray(0)
        val total = words.sumOf { it.size } + (words.size - 1)
        val joined = CharArray(total)
        var offset = 0
        words.forEachIndexed { index, word ->
            if (index > 0) joined[offset++] = ' '
            word.copyInto(joined, offset)
            offset += word.size
        }
        return joined
    } finally {
        words.forEach { it.fill('\u0000') }
    }
}

private fun extractTargetWords(snapshot: Array<CharArray>, positions: IntArray): Array<CharArray>? {
    if (snapshot.isEmpty() || positions.isEmpty() || positions.any { it !in 1..snapshot.size }) return null
    return Array(positions.size) { index -> snapshot[positions[index] - 1].copyOf() }
}

/**
 * Builds a 12-word shuffled candidate pool (3 target words + 9 distinct randomly-chosen decoys)
 * using [SecureRandom], returning `(pool, targetPoolIndices)`. Never returns words in sequential phrase order.
 */
internal fun buildShuffledChallengePool(
    snapshot: Array<CharArray>,
    positions: IntArray,
    random: SecureRandom = SecureRandom()
): Pair<Array<CharArray>, IntArray>? {
    if (snapshot.isEmpty() || positions.isEmpty() || positions.any { it !in 1..snapshot.size }) return null
    val targets = positions.map { it - 1 }
    val targetSet = targets.toSet()
    val decoys = snapshot.indices.filter { it !in targetSet }.toMutableList()
    shuffleWith(decoys, random)
    val chosenDecoys = decoys.take(CHALLENGE_DECOY_COUNT)
    val poolIndices = (targets + chosenDecoys).toMutableList()
    shuffleWith(poolIndices, random)
    val pool = Array(poolIndices.size) { snapshot[poolIndices[it]].copyOf() }
    val targetPoolIndices = IntArray(targets.size) { slot -> poolIndices.indexOf(targets[slot]) }
    return pool to targetPoolIndices
}

private fun <T> shuffleWith(items: MutableList<T>, random: SecureRandom) {
    for (index in items.lastIndex downTo 1) {
        val swap = random.nextInt(index + 1)
        val tmp = items[index]
        items[index] = items[swap]
        items[swap] = tmp
    }
}
