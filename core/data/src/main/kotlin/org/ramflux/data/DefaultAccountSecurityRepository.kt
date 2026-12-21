// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data

import java.util.Base64
import java.util.UUID
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.ramflux.sdk.*

/** [stores] stop an account's media work before Lock now; [clock] gives Unix seconds; the pairing lease starts now. */
internal class DefaultAccountSecurityRepository(
    private val transport: RepositoryTransport,
    private val stores: AccountScopedStores = AccountScopedStores(),
    private val joinRecoveryDelayMs: Long = JOIN_RECOVERY_DELAY_MS,
    private val clock: () -> Long = { System.currentTimeMillis() / 1000 },
) : AccountSecurityRepository {
    private val devices = DefaultDevicesRepository(transport)
    private val contacts = DefaultContactsRepository(transport)
    private val accounts = DefaultAccountsRepository(transport)
    private val usernames = DefaultUsernamesRepository(transport)
    private val usernameClaimer = UsernameClaimer(transport, usernames)
    private val calls = DefaultCallsRepository(transport)

    override suspend fun usernameStatus(account: String): ClientResult<UsernameState> {
        if (account.isBlank() || account.length > 4096) return ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.NONE))
        val body = kotlinx.serialization.json.buildJsonObject { put("operation_id", kotlinx.serialization.json.JsonNull) }
        return when (val reply = usernames.status(RepositoryContext(account), body)) {
            is CoreResult.Failure -> ClientResult.Failed(reply.error.appProblem())
            is CoreResult.Success -> {
                val parsed = UsernameStatusReader.status(reply.value)
                ClientResult.Ready(
                    if (parsed != null) {
                        UsernameState(parsed.name, parsed.state, parsed.reason)
                    } else {
                        UsernameState(null, "empty", null)
                    }
                )
            }
        }
    }

    override suspend fun claimUsername(account: String, name: String, phrase: CharArray): ClientResult<UsernameClaimResult> {
        // The phrase is erased on every path: the bytes are taken here and wiped by the SDK call or on refusal.
        val secret = try { SecretBytes.utf8Of(phrase) } catch (_: IllegalArgumentException) {
            return ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.NONE))
        }
        if (!valid(account) || name.isBlank() || name.length > MAX_USERNAME_INPUT) {
            secret.close()
            return ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.NONE))
        }
        return when (val result = usernameClaimer.claim(account, name, secret)) {
            is CoreResult.Failure -> ClientResult.Failed(result.appProblem())
            is CoreResult.Success -> ClientResult.Ready(result.value)
        }
    }

    override suspend fun beginPairing(
        account: String,
        displayName: String,
        leaseSeconds: Long,
        rendezvousQr: String?,
    ): ClientResult<PairingInvitation> {
        val trimmedName = displayName.trim()
        if (!valid(account) || trimmedName.isEmpty() || trimmedName.toByteArray(Charsets.UTF_8).size > MAX_DISPLAY_NAME_BYTES || leaseSeconds !in 3600L..MAX_LEASE_SECONDS) {
            return invalid()
        }
        val normalizedQr = if (rendezvousQr != null) {
            PairingRendezvousQr.parse(rendezvousQr)?.canonicalPayload ?: return invalid()
        } else {
            null
        }
        val deviceLabel = normalizePairingDeviceLabel(trimmedName)
        val now = clock()
        val body = SecretBody.fields {
            header("Begin")
            charArrays("capabilities", CAPABILITIES.map { it.toCharArray() }.toTypedArray())
            publicUnsigned("lease_not_before", now.toULong())
            publicUnsigned("lease_expires_at", (now + leaseSeconds).toULong())
            publicText("display_name", trimmedName)
            if (deviceLabel != null) {
                publicText("device_label", deviceLabel)
                publicText("platform", PAIRING_PLATFORM)
            }
            if (normalizedQr != null) {
                publicText("rendezvous_qr", normalizedQr)
            }
        }
        return when (val reply = devices.pairBegin(context(account), body)) {
            is CoreResult.Failure -> ClientResult.Failed(reply.appProblem())
            is CoreResult.Success -> when (val read = PairingMetadataReader.read(reply.value)) {
                is CoreResult.Failure -> ClientResult.Failed(read.error.appProblem())
                is CoreResult.Success -> when (val outcome = read.value) {
                    is PairingOutcomeDisplay.Invitation -> ClientResult.Ready(
                        PairingInvitation(outcome.value.operationId, outcome.value.generation, outcome.value.expiresAt, outcome.value.token)
                    )
                    is PairingOutcomeDisplay.Refused -> refused(outcome)
                    is PairingOutcomeDisplay.Update -> invalid()
                }
            }
        }
    }

    override suspend fun joinPairing(token: CharArray, code: CharArray, displayName: String): ClientResult<JoinedPairing> {
        val codeForCallback = code.copyOf()
        try {
            val trimmedName = displayName.trim()
            if (trimmedName.isEmpty() || trimmedName.toByteArray(Charsets.UTF_8).size > MAX_DISPLAY_NAME_BYTES) return invalid()
            AccountCode.newCodeRefusal(code)?.let { return codeRefused(it) }
            val decoded = decodePairingToken(token) ?: return invalid()
            val tokenBytes = decoded.first
            val requestId = decoded.second
            val deviceLabel = normalizePairingDeviceLabel(trimmedName)
            val body = try {
                SecretBody.fields {
                    header("Join")
                    rawJsonObject("token", tokenBytes)
                    publicText("display_name", trimmedName)
                    if (deviceLabel != null) {
                        publicText("device_label", deviceLabel)
                        publicText("platform", PAIRING_PLATFORM)
                    }
                }
            } catch (_: IllegalArgumentException) {
                tokenBytes.close()
                return invalid()
            }
            val accountId = "account-${UUID.randomUUID()}"
            val context = RepositoryContext(
                accountId,
                UUID.randomUUID().toString(),
                deadlineUnixMs = System.currentTimeMillis() + ATTENDED_DEADLINE_MS,
            )
            val reply = try {
                transport.withAttendedCode(accountId, answer = { codeForCallback.copyOf() }) {
                    devices.pairJoin(context, body)
                }
            } catch (_: AttendedCodeBusyException) {
                body.close()
                return codeRefused(AccountCodeRefusal.APP_LOCK_CHANGE_BUSY)
            }
            return when (reply) {
                is CoreResult.Failure -> {
                    val problem = reply.appProblem()
                    if (problem.outcome == ClientOutcome.UNKNOWN && requestId != null) {
                        recoverJoinedPairing(accountId, requestId) ?: ClientResult.Failed(problem)
                    } else {
                        ClientResult.Failed(problem)
                    }
                }
                is CoreResult.Success -> when (val read = PairingMetadataReader.read(reply.value)) {
                    is CoreResult.Failure -> ClientResult.Failed(read.error.appProblem())
                    is CoreResult.Success -> when (val outcome = read.value) {
                        is PairingOutcomeDisplay.Update -> ClientResult.Ready(JoinedPairing(accountId, outcome.value.state()))
                        is PairingOutcomeDisplay.Refused -> refused(outcome)
                        is PairingOutcomeDisplay.Invitation -> {
                            outcome.value.token.close()
                            invalid()
                        }
                    }
                }
            }
        } finally {
            token.fill('\u0000')
            code.fill('\u0000')
            codeForCallback.fill('\u0000')
        }
    }

    override suspend fun pairingStatus(account: String, operationId: String, generation: ULong): ClientResult<PairingState> {
        if (!valid(account) || !operation(operationId)) return invalid()
        val body = buildJsonObject {
            put("schema", "ramflux.pairing.StatusRequest.v2"); put("version", 2)
            put("operation_id", operationId); put("generation", generation.toLong())
        }
        return update(devices.pairStatus(RepositoryContext(account), body), operationId)
    }

    override suspend fun confirmPairing(account: String, state: PairingState, match: Boolean): ClientResult<PairingState> {
        val transcript = state.transcriptHash
        if (!valid(account) || state.phase != PairingPhase.SAS_PENDING || transcript == null) return invalid()
        val body = SecretBody.fields {
            header("Confirm"); base(state)
            publicText("transcript_hash", transcript); publicFlag("match", match)
        }
        return update(devices.pairConfirm(context(account), body), state.operationId)
    }

    override suspend fun approvePairing(account: String, state: PairingState, approved: Boolean): ClientResult<PairingState> {
        val transcript = state.transcriptHash
        val proposal = state.proposalHash
        if (!valid(account) || state.phase != PairingPhase.PROPOSAL_PENDING || transcript == null || proposal == null) return invalid()
        val body = SecretBody.fields {
            header("Approve"); base(state)
            publicText("transcript_hash", transcript); publicText("proposal_hash", proposal); publicFlag("approved", approved)
        }
        return update(devices.pairApprove(context(account), body), state.operationId)
    }

    override suspend fun cancelPairing(account: String, operationId: String, generation: ULong): ClientResult<PairingState> {
        if (!valid(account) || !operation(operationId)) return invalid()
        val body = SecretBody.fields {
            header("Cancel"); publicText("operation_id", operationId); publicUnsigned("generation", generation)
        }
        return update(devices.pairCancel(context(account), body), operationId)
    }

    override suspend fun appLockState(account: String): ClientResult<AppLockStatus> {
        if (!valid(account)) return invalid()
        return transport.unattended(account) {
            appLock(accounts.accountApp_lockState(RepositoryContext(account), JsonObject(emptyMap())))
        }
    }

    override suspend fun configureAppLock(account: String, enabled: Boolean, timeoutMs: Long, answer: suspend () -> CharArray?): ClientResult<Unit> {
        if (!valid(account) || timeoutMs !in 0L..AccountSecurityRepository.MAX_APP_LOCK_TIMEOUT_MS) return invalid()
        val body = buildJsonObject { put("enabled", enabled); put("timeout_ms", timeoutMs) }
        // The attended code window is 60 s; the deadline covers it with a margin, and only this call sets it.
        val context = RepositoryContext(account, deadlineUnixMs = System.currentTimeMillis() + ATTENDED_DEADLINE_MS)
        val reply = try {
            transport.unattended(account) {
                transport.withAttendedCode(account, answer) { accounts.accountApp_lockConfigure(context, body) }
            }
        } catch (_: AttendedCodeBusyException) {
            // A second attended change while one runs: refused before the core sees it, with its own typed refusal.
            return codeRefused(AccountCodeRefusal.APP_LOCK_CHANGE_BUSY)
        }
        return when (reply) {
            is CoreResult.Failure -> ClientResult.Failed(reply.appProblem())
            is CoreResult.Success -> ClientResult.Ready(Unit)
        }
    }

    override suspend fun lockApp(account: String): ClientResult<Unit> {
        if (!valid(account)) return invalid()
        // Media work of the account stops before the SDK fences it; the app unlock admits it again.
        stores.seal(account)
        return when (val reply = transport.unattended(account) { accounts.accountApp_lockLock(RepositoryContext(account, UUID.randomUUID().toString()), JsonObject(emptyMap())) }) {
            is CoreResult.Failure -> {
                // The lock may have been applied although its answer failed: the account is admitted again only when its
                // app lock reads unlocked now. Any other answer keeps it closed until the next unlock.
                val state = (appLockState(account) as? ClientResult.Ready)?.value?.state
                if (state == AppLockState.UNLOCKED || state == AppLockState.ARMED) stores.admit(account)
                ClientResult.Failed(reply.appProblem())
            }
            is CoreResult.Success -> ClientResult.Ready(Unit)
        }
    }

    override suspend fun appLockLifecycle(account: String, state: String): ClientResult<AppLockState> {
        if (!valid(account) || state !in APP_LOCK_STATES) return invalid()
        val body = buildJsonObject { put("state", state) }
        val reply = transport.unattended(account) { accounts.accountApp_lockLifecycle(RepositoryContext(account), body) }
        return when (reply) {
            is CoreResult.Failure -> ClientResult.Failed(reply.appProblem())
            is CoreResult.Success -> AppLockState.parse((((reply.value["body"] as? JsonObject)?.get("state")) as? JsonPrimitive)?.contentOrNull)
                ?.let { ClientResult.Ready(it) } ?: invalid()
        }
    }

    private fun appLock(reply: CoreResult<JsonObject>): ClientResult<AppLockStatus> = when (reply) {
        is CoreResult.Failure -> ClientResult.Failed(reply.appProblem())
        is CoreResult.Success -> (reply.value["body"] as? JsonObject)?.let { AppLockStatus.read(it) }?.let { ClientResult.Ready(it) } ?: invalid()
    }

    override suspend fun requestPolicy(account: String): ClientResult<ContactRequestPolicy> {
        if (!valid(account)) return invalid()
        return policy(contacts.requestsPolicyGet(RepositoryContext(account), buildJsonObject {}))
    }

    override suspend fun setRequestPolicy(account: String, policy: ContactRequestPolicy): ClientResult<ContactRequestPolicy> {
        if (!valid(account)) return invalid()
        val body = SecretBody.fields { publicText("contact_requests", policy.wire) }
        return policy(contacts.requestsPolicySet(context(account), body))
    }

    override suspend fun accountReach(account: String): ClientResult<AccountReachState> {
        if (!valid(account)) return invalid()
        return reach(accounts.accountReachGet(RepositoryContext(account), buildJsonObject {}))
    }

    override suspend fun setAccountReach(
        account: String,
        mode: AccountReachMode,
        expectedRevision: Long,
    ): ClientResult<AccountReachState> {
        if (!valid(account) || expectedRevision < 0L) return invalid()
        val op = java.util.UUID.randomUUID().toString()
        val payload = buildJsonObject {
            put("mode", mode.wire)
            put("expected_revision", expectedRevision)
            put("operation_id", op)
        }
        val body = SecretBody.takeJson(payload.toString().toByteArray(Charsets.UTF_8))
        return reach(accounts.accountReachSet(RepositoryContext(account, op), body))
    }

    private fun reach(reply: CoreResult<SecretReply>): ClientResult<AccountReachState> = when (reply) {
        is CoreResult.Failure -> ClientResult.Failed(reply.appProblem())
        is CoreResult.Success -> org.ramflux.sdk.AccountReachReader.read(reply.value)?.let { parsed ->
            val mode = AccountReachMode.fromWire(parsed.mode.wire)
            if (mode != null) ClientResult.Ready(AccountReachState(mode, parsed.revision)) else null
        } ?: ClientResult.Failed(CoreError.InvalidResponse().appProblem())
    }

    override suspend fun callAlwaysRelay(account: String): ClientResult<Boolean> {
        if (!valid(account)) return invalid()
        return alwaysRelay(calls.settingsGet(RepositoryContext(account), buildJsonObject {}))
    }

    override suspend fun setCallAlwaysRelay(account: String, alwaysRelay: Boolean): ClientResult<Boolean> {
        if (!valid(account)) return invalid()
        val payload = buildJsonObject { put("always_relay", alwaysRelay) }
        val body = SecretBody.takeJson(payload.toString().toByteArray(Charsets.UTF_8))
        return alwaysRelay(calls.settingsSet(context(account), body))
    }

    private fun alwaysRelay(reply: CoreResult<SecretReply>): ClientResult<Boolean> = when (reply) {
        is CoreResult.Failure -> ClientResult.Failed(reply.appProblem())
        is CoreResult.Success -> when (val read = SettingsMetadataReader.callAlwaysRelay(reply.value)) {
            is CoreResult.Failure -> ClientResult.Failed(read.error.appProblem())
            is CoreResult.Success -> ClientResult.Ready(read.value)
        }
    }

    override suspend fun changeAccountCode(account: String, current: CharArray, next: CharArray): ClientResult<Unit> {
        try {
            if (!valid(account) || !AccountCode.complete(current)) return codeRefused(AccountCodeRefusal.NOT_SIX_DIGITS)
            AccountCode.newCodeRefusal(next)?.let { return codeRefused(it) }
            if (current.contentEquals(next)) return ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.NONE, statusName = SAME_CODE))
            // The SDK field names keep their historical "passphrase"; their values are six-digit account codes.
            val body = SecretBody.fields { chars("old_passphrase", current); chars("new_passphrase", next) }
            return when (val reply = accounts.accountPassphraseRotate(context(account), body)) {
                is CoreResult.Failure -> ClientResult.Failed(reply.appProblem())
                is CoreResult.Success -> {
                    reply.value.close()
                    ClientResult.Ready(Unit)
                }
            }
        } finally {
            current.fill('\u0000')
            next.fill('\u0000')
        }
    }

    private fun policy(reply: CoreResult<SecretReply>): ClientResult<ContactRequestPolicy> = when (reply) {
        is CoreResult.Failure -> ClientResult.Failed(reply.appProblem())
        is CoreResult.Success -> when (val read = SettingsMetadataReader.requestPolicy(reply.value)) {
            is CoreResult.Failure -> ClientResult.Failed(read.error.appProblem())
            is CoreResult.Success -> ClientResult.Ready(ContactRequestPolicy.entries.first { it.wire == read.value })
        }
    }

    private fun update(reply: CoreResult<SecretReply>, operationId: String): ClientResult<PairingState> = when (reply) {
        is CoreResult.Failure -> ClientResult.Failed(reply.appProblem())
        is CoreResult.Success -> when (val read = PairingMetadataReader.read(reply.value)) {
            is CoreResult.Failure -> ClientResult.Failed(read.error.appProblem())
            is CoreResult.Success -> when (val outcome = read.value) {
                is PairingOutcomeDisplay.Update -> outcome.value.takeIf { it.operationId == operationId }?.let { ClientResult.Ready(it.state()) } ?: invalid()
                is PairingOutcomeDisplay.Refused -> refused(outcome)
                is PairingOutcomeDisplay.Invitation -> {
                    outcome.value.token.close()
                    invalid()
                }
            }
        }
    }

    private fun PairingUpdateDisplay.state() = PairingState(
        operationId, generation, PairingPhase.entries.first { it.wire == phase }, expiresAt, transcriptHash, emojiIndices,
        peerDevice, peerName, capabilities, leaseExpiresAt, proposalHash, result,
    )

    private fun SecretFields.header(name: String) {
        publicText("schema", "ramflux.pairing.$name.v2")
        publicUnsigned("version", 2u)
    }
    private fun SecretFields.base(state: PairingState) {
        publicText("operation_id", state.operationId)
        publicUnsigned("generation", state.generation)
    }
    /**
     * Recovers an in-flight `device.pair.join` whose outcome was unconfirmed (`ClientOutcome.UNKNOWN`) by polling
     * `device.pair.status(operation_id = requestId, generation = 1)` with brief backoff retries.
     */
    private suspend fun recoverJoinedPairing(accountId: String, requestId: String): ClientResult<JoinedPairing>? {
        repeat(JOIN_RECOVERY_ATTEMPTS) { attempt ->
            if (attempt > 0 && joinRecoveryDelayMs > 0L) delay(joinRecoveryDelayMs)
            when (val status = pairingStatus(accountId, requestId, 1uL)) {
                is ClientResult.Ready -> return ClientResult.Ready(JoinedPairing(accountId, status.value))
                is ClientResult.Unavailable -> return null
                is ClientResult.Failed -> Unit
            }
        }
        return null
    }

    /**
     * Decodes a pairing invitation token from either a `ramflux-pair-v2:<base64url>` link code or raw JSON `{...}`,
     * returning the secret bytes alongside the public `invitation.body.request_id` (if present).
     * Wipes all intermediate char/byte buffers on every path.
     */
    private fun decodePairingToken(token: CharArray): Pair<SecretBytes, String?>? {
        var start = 0
        var end = token.size
        while (start < end && token[start].isWhitespace()) start++
        while (end > start && token[end - 1].isWhitespace()) end--
        if (end <= start) return null
        val trimmedLen = end - start
        val hasPrefix = trimmedLen > PAIR_LINK_PREFIX.length &&
            (0 until PAIR_LINK_PREFIX.length).all { token[start + it] == PAIR_LINK_PREFIX[it] }
        val rawBytes: ByteArray = if (!hasPrefix) {
            val copy = token.copyOfRange(start, end)
            val encoded = try {
                SecretBytes.utf8Of(copy)
            } catch (_: IllegalArgumentException) {
                return null
            } finally {
                copy.fill('\u0000')
            }
            encoded.useOnce { it.copyOf() }
        } else {
            val payloadStart = start + PAIR_LINK_PREFIX.length
            val payload = token.copyOfRange(payloadStart, end)
            val encoded = try {
                SecretBytes.utf8Of(payload)
            } catch (_: IllegalArgumentException) {
                return null
            } finally {
                payload.fill('\u0000')
            }
            try {
                encoded.useOnce { raw -> Base64.getUrlDecoder().decode(raw) }
            } catch (_: IllegalArgumentException) {
                return null
            }
        }
        val requestId = PairingMetadataReader.inviteRequestId(rawBytes)
        return SecretBytes.take(rawBytes) to requestId
    }

    private fun context(account: String) = RepositoryContext(account, UUID.randomUUID().toString())
    private fun valid(value: String) = value.isNotBlank() && value.length <= 128
    private fun operation(value: String) = value.isNotBlank() && value.length <= 128
    private fun refused(outcome: PairingOutcomeDisplay.Refused) = ClientResult.Failed(
        ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.REFUSED, statusName = outcome.code, retryAfterSecs = outcome.retryAfterMillis?.let { (it + 999) / 1000 })
    )
    private fun codeRefused(refusal: AccountCodeRefusal) = ClientResult.Failed(
        ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.NONE, statusName = refusal.name.lowercase())
    )
    private fun invalid() = ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.NONE))

    private companion object {
        /** Sorted, as the SDK normalises them (`rights` in `local_dto.rs`). */
        val CAPABILITIES = listOf("call", "group", "message", "register", "sync")
        const val MAX_LEASE_SECONDS = 2_592_000L
        const val MAX_DISPLAY_NAME_BYTES = 128
        const val PAIRING_PLATFORM = "android"
        const val MAX_USERNAME_INPUT = 65
        /** The attended code window (60 s) plus a margin: the default request deadline would cut it short. */
        const val ATTENDED_DEADLINE_MS = 90_000L
        const val JOIN_RECOVERY_ATTEMPTS = 5
        const val JOIN_RECOVERY_DELAY_MS = 500L
        const val PAIR_LINK_PREFIX = "ramflux-pair-v2:"
        val APP_LOCK_STATES = setOf(APP_LOCK_FOREGROUND, APP_LOCK_BACKGROUND, APP_LOCK_DEVICE_LOCKED)
    }
}

/** Client-side refusal name: the new account code equals the current one. */
const val SAME_CODE = "same_code"

