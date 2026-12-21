// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.onboarding
import kotlinx.coroutines.flow.MutableStateFlow
import org.ramflux.data.*

/** Fakes retain the production contract: read failures are not empty successes; setup needs custody. */
class FakeAccountAccess : AccountAccessRepository {
    var reads = 0
    var selections = 0
    var setups = 0
    var unlocks = 0
    var lastUnlockId: String? = null
    var unlockResult: ClientResult<Unit> = ClientResult.Ready(Unit)
    var listing: suspend () -> ClientResult<AccountCatalog> = { ClientResult.Ready(AccountCatalog(emptyList(), null)) }
    override suspend fun list(): ClientResult<AccountCatalog> {
        reads++
        return listing()
    }
    override suspend fun select(id: String): ClientResult<Unit> {
        selections++
        return when (val result = list()) {
            is ClientResult.Ready -> if (result.value.accounts.any { it.id == id && it.unlocked }) {
                ClientResult.Ready(
                    Unit
                )
            } else {
                unavailable()
            }
            is ClientResult.Failed -> result
            is ClientResult.Unavailable -> result
        }
    }
    override suspend fun unlock(id: String, passphrase: CharArray): ClientResult<Unit> {
        unlocks++
        lastUnlockId = id
        passphrase.fill('\u0000')
        return unlockResult
    }
    var networkingReads = 0
    var networking: (Int) -> ClientResult<Boolean> = { unavailable() }
    override suspend fun networkingLive(id: String): ClientResult<Boolean> = networking(++networkingReads)
    val forgotten = mutableListOf<String>()
    override suspend fun removeLocal(id: String): ClientResult<Unit> {
        forgotten += id
        return ClientResult.Ready(Unit)
    }
    var labels: Map<String, String> = emptyMap()
    override fun knownLabel(id: String): String? = labels[id]
    val announced = mutableListOf<String?>()
    override fun announceRemoved(name: String?) {
        announced += name
    }
    override suspend fun setup(action: AccountSetupAction): ClientResult<Unit> {
        setups++
        return unavailable()
    }
    private fun unavailable() = ClientResult.Unavailable(ClientFeature.ONBOARDING, UnavailableReason.CUSTODY_PROVIDER_REQUIRED)
}

class FakeOnboardingSecurity : AccountSecurityRepository {
    var joinResult: ClientResult<JoinedPairing> = ClientResult.Unavailable(ClientFeature.SETTINGS, UnavailableReason.UNSUPPORTED_BY_CORE)
    val statuses = ArrayDeque<ClientResult<PairingState>>()
    var confirmResult: ClientResult<PairingState>? = null
    var cancelResult: ClientResult<PairingState>? = null
    val joinedTokens = mutableListOf<String>()
    val confirmedMatches = mutableListOf<Boolean>()
    var cancels = 0

    override suspend fun joinPairing(token: CharArray, code: CharArray, displayName: String): ClientResult<JoinedPairing> {
        joinedTokens.add(String(token))
        token.fill('\u0000')
        code.fill('\u0000')
        return joinResult
    }
    override suspend fun pairingStatus(account: String, operationId: String, generation: ULong): ClientResult<PairingState> =
        statuses.removeFirstOrNull() ?: ClientResult.Failed(
            ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.NONE, statusName = PairingWireResult.NOT_FOUND)
        )
    override suspend fun confirmPairing(account: String, state: PairingState, match: Boolean): ClientResult<PairingState> {
        confirmedMatches.add(match)
        val next = if (match) PairingPhase.MUTUALLY_CONFIRMED else PairingPhase.CANCELLED
        return confirmResult ?: ClientResult.Ready(state.copy(phase = next))
    }
    override suspend fun cancelPairing(account: String, operationId: String, generation: ULong): ClientResult<PairingState> {
        cancels++
        return cancelResult ?: ClientResult.Ready(
            PairingState(operationId, generation, PairingPhase.CANCELLED, 0L, null, null, null, null, emptyList(), 0L, null, "Cancelled")
        )
    }
    override suspend fun beginPairing(account: String, displayName: String, leaseSeconds: Long, rendezvousQr: String?) =
        ClientResult.Unavailable(ClientFeature.SETTINGS, UnavailableReason.UNSUPPORTED_BY_CORE)
    override suspend fun approvePairing(account: String, state: PairingState, approved: Boolean) =
        ClientResult.Unavailable(ClientFeature.SETTINGS, UnavailableReason.UNSUPPORTED_BY_CORE)
    override suspend fun requestPolicy(account: String) =
        ClientResult.Unavailable(ClientFeature.SETTINGS, UnavailableReason.UNSUPPORTED_BY_CORE)
    override suspend fun setRequestPolicy(account: String, policy: ContactRequestPolicy) =
        ClientResult.Unavailable(ClientFeature.SETTINGS, UnavailableReason.UNSUPPORTED_BY_CORE)
    override suspend fun changeAccountCode(account: String, current: CharArray, next: CharArray): ClientResult<Unit> {
        current.fill('\u0000')
        next.fill('\u0000')
        return ClientResult.Unavailable(ClientFeature.SETTINGS, UnavailableReason.UNSUPPORTED_BY_CORE)
    }
}
class FakeNodeSetup : NodeSetupRepository {
    override var builtinNodes: List<BuiltinNode> = emptyList()
    var reads = 0
    var discoveries = 0
    var lastAddress: String? = null
    var confirmations = 0
    var lastConfirmed: DiscoveredNode? = null
    var listing: ClientResult<List<SavedNode>> = ClientResult.Ready(emptyList())
    var discoverResult: suspend () -> ClientResult<DiscoveredNode> = { ClientResult.Ready(candidate()) }
    var confirmResult: ClientResult<Unit> = ClientResult.Ready(Unit)
    override suspend fun list(): ClientResult<List<SavedNode>> {
        reads++
        return listing
    }
    override suspend fun discover(address: String): ClientResult<DiscoveredNode> {
        discoveries++
        lastAddress = address
        return discoverResult()
    }
    var lastOperatorKey: String? = null
    override suspend fun confirm(candidate: DiscoveredNode, operatorKey: String): ClientResult<Unit> {
        confirmations++
        lastConfirmed = candidate
        lastOperatorKey = operatorKey
        return if (candidate.node.keyChanged && operatorKey.isBlank()) {
            ClientResult.Unavailable(
                ClientFeature.ONBOARDING,
                UnavailableReason.UNSUPPORTED_BY_CORE
            )
        } else {
            confirmResult
        }
    }
    var selections = 0
    var lastSelected: String? = null
    override suspend fun select(id: String): ClientResult<Unit> {
        selections++
        lastSelected = id
        return when (val result = list()) {
            is ClientResult.Ready -> if (result.value.any { it.id == id && !it.keyChanged && it.enabled }) {
                ClientResult.Ready(Unit)
            } else {
                ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.NONE))
            }
            is ClientResult.Failed -> result
            is ClientResult.Unavailable -> result
        }
    }
    companion object {
        fun candidate(changed: Boolean = false, pinSource: String? = null) =
            DiscoveredNode(SavedNode("node", "https://node.example", "public-key", false, changed, true, pinSource), "a".repeat(64))
    }
}
class FakeAccountCeremony : AccountCeremonyRepository {
    var begins = 0
    var cancels = 0
    var lastName: String? = null
    var lastNode: String? = null
    var heldWords: Array<CharArray> = emptyArray()
    var beforePhrase: (() -> Unit)? = null
    var beginResult: ClientResult<CeremonyPending>? = null
    var confirmations = 0
    var confirmResult: suspend (Array<CharArray>, CharArray) -> ClientResult<String> = { _, _ ->
        ClientResult.Ready("account-created")
    }
    override suspend fun beginCreate(displayName: String, nodeId: String?): ClientResult<CeremonyPending> {
        begins++
        lastName = displayName
        lastNode = nodeId
        return beginResult ?: ClientResult.Ready(CeremonyPending("ceremony-1", 60_000))
    }
    override suspend fun showPhrase(): ClientResult<RecoveryPhrase> {
        beforePhrase?.invoke()
        heldWords = Array(24) { "alpha$it".toCharArray() }
        return ClientResult.Ready(RecoveryPhrase(heldWords))
    }
    override suspend fun challenge(): ClientResult<IntArray> = ClientResult.Ready(intArrayOf(2, 15, 24))
    override suspend fun confirm(words: Array<CharArray>, passphrase: CharArray): ClientResult<String> {
        confirmations++
        return confirmResult(words, passphrase)
    }
    override suspend fun cancel(): ClientResult<Unit> {
        cancels++
        return ClientResult.Ready(Unit)
    }
    var recoverBegins = 0
    var recoverCancels = 0
    var heldRecovery: Pair<CharArray, CharArray>? = null
    var lastAnchor: String? = null
    var recoverResult: ClientResult<String> = ClientResult.Ready("a")
    override suspend fun beginRecover(accountId: String): ClientResult<RecoveryPending> {
        recoverBegins++
        return ClientResult.Ready(RecoveryPending(accountId, "anchor-abcd-efgh"))
    }
    override suspend fun confirmRecover(phrase: CharArray, code: CharArray, anchor: String): ClientResult<String> {
        heldRecovery = phrase to code
        lastAnchor = anchor
        phrase.fill('\u0000')
        code.fill('\u0000')
        return recoverResult
    }
    override suspend fun cancelRecover(): ClientResult<Unit> {
        recoverCancels++
        return ClientResult.Ready(Unit)
    }
}
open class FakeOnboardingSession : ClientSessionRepository {
    override val status = MutableStateFlow(ClientSnapshot(ClientPhase.OPEN, 1))
    var rechecks = 0
    override suspend fun foreground() {}
    override suspend fun recheckAppLock() {
        rechecks++
    }
    fun advanceGeneration() {
        status.value = status.value.copy(generation = status.value.generation + 1)
    }
    fun retire() {
        status.value = status.value.copy(phase = ClientPhase.CLOSED)
    }
    override suspend fun background() {
        retire()
    }
    override suspend fun availability(feature: ClientFeature): ClientResult<Unit> = ClientResult.Ready(Unit)
}

class FakePendingBiometricSeal : PendingBiometricSeal {
    var committedAccountId: String? = null
    var closed = false

    override fun commit(accountId: String) {
        committedAccountId = accountId
    }

    override fun close() {
        closed = true
    }
}

class FakeBiometricUnlockStore(
    var currentAvailability: BiometricAvailability = BiometricAvailability.AVAILABLE
) : BiometricUnlockStore {
    val enrolled = mutableSetOf<String>()
    var prepareCode: CharArray = "482915".toCharArray()
    var lastSeal: FakePendingBiometricSeal? = null
    var prepareResult: (() -> BiometricPrepareResult)? = null
    var unsealResult: ((String) -> BiometricUnsealResult)? = null
    val cleared = mutableListOf<String>()

    override fun availability(): BiometricAvailability = currentAvailability

    override fun isEnrolledForAccount(accountId: String): Boolean = accountId in enrolled

    override suspend fun prepareSealedCode(
        activity: androidx.fragment.app.FragmentActivity,
        copy: BiometricPromptCopy
    ): BiometricPrepareResult {
        prepareResult?.let { return it() }
        if (currentAvailability != BiometricAvailability.AVAILABLE) return BiometricPrepareResult.Unavailable
        val seal = FakePendingBiometricSeal().also { lastSeal = it }
        return BiometricPrepareResult.Ready(prepareCode.copyOf(), seal)
    }

    override suspend fun unsealAccountCode(
        activity: androidx.fragment.app.FragmentActivity,
        accountId: String,
        copy: BiometricPromptCopy
    ): BiometricUnsealResult {
        unsealResult?.let { return it(accountId) }
        if (currentAvailability != BiometricAvailability.AVAILABLE || accountId !in enrolled) {
            return BiometricUnsealResult.Unavailable
        }
        return BiometricUnsealResult.Unsealed(prepareCode.copyOf())
    }

    override fun clear(accountId: String) {
        enrolled.remove(accountId)
        cleared.add(accountId)
    }
}

class FakeSystemCredentialStore(
    override var isSupported: Boolean = true
) : SystemCredentialStore {
    var lastSavedId: String? = null
    var lastSavedPhrase: String? = null
    var saveResult: CredentialSaveResult = CredentialSaveResult.Saved
    var loadResult: () -> CredentialLoadResult = { CredentialLoadResult.NoCredential }

    override suspend fun saveRecoveryPhrase(activity: android.app.Activity, id: String, phrase: CharArray): CredentialSaveResult {
        lastSavedId = id
        lastSavedPhrase = String(phrase)
        phrase.fill('\u0000')
        return saveResult
    }

    override suspend fun loadRecoveryPhrase(activity: android.app.Activity): CredentialLoadResult = loadResult()
}
