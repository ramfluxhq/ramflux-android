// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data

import java.io.Closeable
import java.text.Normalizer
import org.ramflux.sdk.SecretBytes

/** Who may start a conversation by contact request (`contact.requests.policy.*`). */
enum class ContactRequestPolicy(val wire: String) { MANUAL("manual"), AUTO_ACCEPT("auto_accept") }

/** Pairing phases in the SDK's order (`ramflux-protocol` `custody/pairing/local_dto.rs` `PHASES`). */
enum class PairingPhase(val wire: String, val terminal: Boolean = false) {
    INVITED("invited"), COMMITMENTS("commitments"), REVEALED("revealed"), SAS_PENDING("sas_pending"),
    MUTUALLY_CONFIRMED("mutually_confirmed"), PROPOSAL_PENDING("proposal_pending"), PREPARED("prepared"),
    SUBMITTED("submitted"), ACKNOWLEDGED("acknowledged"), LOCALLY_INSTALLED("locally_installed"),
    COMPLETED("completed", true), CANCELLED("cancelled", true), EXPIRED("expired", true), REJECTED("rejected", true),
}

/**
 * The show-once invitation this phone (the account's primary) hands to the joining device. [token] is the
 * SDK's invitation token as erasable UTF-8 bytes; [close] erases it. It is never logged or persisted.
 */
class PairingInvitation(val operationId: String, val generation: ULong, val expiresAt: Long, val token: SecretBytes) : Closeable {
    override fun close() = token.close()
    override fun toString() = "PairingInvitation(<redacted>)"
}

/** One pairing state as the SDK reports it; [peerDevice] and [peerName] describe the joining device. */
data class PairingState(
    val operationId: String,
    val generation: ULong,
    val phase: PairingPhase,
    val expiresAt: Long,
    val transcriptHash: String?,
    val emojiIndices: List<Int>?,
    val peerDevice: String?,
    val peerName: String?,
    val capabilities: List<String>,
    val leaseExpiresAt: Long,
    val proposalHash: String?,
    /** The SDK's pairing result code (terminal phases, or `PublicationPending`). */
    val result: String?,
)

/** SDK wire result/status names for device pairing, shared between data and UI mapping. */
object PairingWireResult {
    const val BUSY = "Busy"
    const val EXPIRED = "Expired"
    const val HEAD_CHANGED = "HeadChanged"
    const val NODE_MISMATCH = "NodeMismatch"
    const val NOT_FOUND = "NotFound"
    const val PRIMARY_REQUIRED = "PrimaryRequired"
    const val PUBLICATION_PENDING = "PublicationPending"
    const val REPLAY = "Replay"
    const val RETIRED = "Retired"
    const val SAS_MISMATCH = "SasMismatch"
    const val UPDATE_REQUIRED = "UpdateRequired"
    const val VAULT_UNAVAILABLE = "VaultUnavailable"
    const val WRONG_CONTEXT = "WrongContext"
}

/** Core's UTF-8 byte bound on a device label (`device_label.rs` `MAX_LABEL_BYTES`). */
const val PAIRING_DEVICE_LABEL_BYTES = 64

/**
 * Strips Unicode control, surrogate, and bidi-control characters, NFC-normalizes, and truncates on code-point
 * boundaries so the UTF-8 encoding fits within [PAIRING_DEVICE_LABEL_BYTES] bytes (`device_label.rs`).
 * Returns `null` when nothing remains after stripping and trimming.
 */
fun normalizePairingDeviceLabel(raw: String): String? {
    val stripped = buildString(raw.length) {
        var i = 0
        while (i < raw.length) {
            val cp = raw.codePointAt(i)
            val count = Character.charCount(cp)
            val type = Character.getType(cp)
            if (type != Character.CONTROL.toInt() && type != Character.SURROGATE.toInt() && !isBidiControlCodePoint(cp)) {
                appendCodePoint(cp)
            }
            i += count
        }
    }.trim()
    if (stripped.isEmpty()) return null
    val normalized = Normalizer.normalize(stripped, Normalizer.Form.NFC)
    if (normalized.toByteArray(Charsets.UTF_8).size <= PAIRING_DEVICE_LABEL_BYTES) {
        return normalized.trim().takeIf { it.isNotEmpty() }
    }
    val bounded = buildString(normalized.length) {
        var usedBytes = 0
        var i = 0
        while (i < normalized.length) {
            val cp = normalized.codePointAt(i)
            val count = Character.charCount(cp)
            val cpBytes = utf8ByteLength(cp)
            if (usedBytes + cpBytes > PAIRING_DEVICE_LABEL_BYTES) break
            appendCodePoint(cp)
            usedBytes += cpBytes
            i += count
        }
    }.trim()
    return bounded.takeIf { it.isNotEmpty() }
}

private fun isBidiControlCodePoint(cp: Int): Boolean =
    cp == 0x061C || cp in 0x200E..0x200F || cp in 0x202A..0x202E || cp in 0x2066..0x2069

private fun utf8ByteLength(cp: Int): Int = when {
    cp <= 0x7F -> 1
    cp <= 0x7FF -> 2
    cp <= 0xFFFF -> 3
    else -> 4
}

/** Formats the model label this phone puts in pairing invitations (`display_name` and `device_label`); bounded to 64 UTF-8 bytes. */
fun defaultPairingDeviceName(manufacturer: String?, model: String?): String {
    val cleanManufacturer = manufacturer?.let(::normalizePairingDeviceLabel).orEmpty()
    val cleanModel = model?.let(::normalizePairingDeviceLabel).orEmpty()
    val combined = when {
        cleanManufacturer.isEmpty() -> cleanModel
        cleanModel.isEmpty() -> cleanManufacturer
        cleanModel.startsWith(cleanManufacturer, ignoreCase = true) -> cleanModel
        else -> "$cleanManufacturer $cleanModel"
    }
    return normalizePairingDeviceLabel(combined) ?: "Android"
}

/** Result of `device.pair.join`: the local account id allocated for the staged pairing and its initial state. */
data class JoinedPairing(val accountId: String, val state: PairingState)

/**
 * Account and security actions: device pairing (inviting and joining), the contact request policy,
 * app lock, reach mode, and account-code rotation.
 */
/** Who may start a direct message to this account (`account.reach.get` / `set`). */
enum class AccountReachMode(val wire: String) {
    CONTACTS_ONLY("contacts_only"),
    OPEN("open");

    companion object {
        fun fromWire(value: String?): AccountReachMode? = entries.firstOrNull { it.wire == value }
    }
}

/** This account's open-account messaging reach state (`account.reach.get` / `set`). */
data class AccountReachState(val mode: AccountReachMode, val revision: Long)

/** This account's username as the directory reports it (`username.status`); [name] is null when none is claimed. */
data class UsernameState(
    val name: String?,
    val state: String = if (name.isNullOrBlank()) "empty" else "committed",
    val reason: String? = null,
)

interface AccountSecurityRepository {
    /**
     * `username.status`. On a node without a provisioned username directory the SDK refuses with its typed
     * directory code (for example `directory_unavailable`), which the settings screen shows as it is.
     */
    suspend fun usernameStatus(account: String): ClientResult<UsernameState> =
        ClientResult.Unavailable(ClientFeature.SETTINGS, UnavailableReason.UNSUPPORTED_BY_CORE)

    /** Claims or changes the account's username; [phrase] is erased by the call and is never stored. */
    suspend fun claimUsername(account: String, name: String, phrase: CharArray): ClientResult<UsernameClaimResult> {
        phrase.fill('\u0000')
        return ClientResult.Unavailable(ClientFeature.SETTINGS, UnavailableReason.UNSUPPORTED_BY_CORE)
    }

    /**
     * `device.pair.begin` with every linked-device capability for [leaseSeconds]; [displayName] names this phone.
     * When [rendezvousQr] is non-null (`ramflux-pair-qr-v2:<base64url>`), Core seals and delivers the invitation
     * directly to the joining device's rendezvous slot before returning.
     */
    suspend fun beginPairing(
        account: String,
        displayName: String,
        leaseSeconds: Long = DEFAULT_LEASE_SECONDS,
        rendezvousQr: String? = null,
    ): ClientResult<PairingInvitation>

    /**
     * Joins an existing account on this device using a primary device's invitation token (`device.pair.join`).
     * [token] and [code] are erased on every path.
     */
    suspend fun joinPairing(token: CharArray, code: CharArray, displayName: String): ClientResult<JoinedPairing> {
        token.fill('\u0000')
        code.fill('\u0000')
        return ClientResult.Unavailable(ClientFeature.SETTINGS, UnavailableReason.UNSUPPORTED_BY_CORE)
    }

    suspend fun pairingStatus(account: String, operationId: String, generation: ULong): ClientResult<PairingState>

    /** Short-authentication-string comparison: [match] false aborts the ceremony. */
    suspend fun confirmPairing(account: String, state: PairingState, match: Boolean): ClientResult<PairingState>

    /** The host's final decision on the joining device's proposal. */
    suspend fun approvePairing(account: String, state: PairingState, approved: Boolean): ClientResult<PairingState>
    suspend fun cancelPairing(account: String, operationId: String, generation: ULong): ClientResult<PairingState>

    suspend fun requestPolicy(account: String): ClientResult<ContactRequestPolicy>
    suspend fun setRequestPolicy(account: String, policy: ContactRequestPolicy): ClientResult<ContactRequestPolicy>

    /** `account.reach.get`: open-account messaging reach mode and revision. */
    suspend fun accountReach(account: String): ClientResult<AccountReachState> =
        ClientResult.Unavailable(ClientFeature.SETTINGS, UnavailableReason.UNSUPPORTED_BY_CORE)

    /** `account.reach.set`: update open-account messaging reach mode (`contacts_only` or `open`). */
    suspend fun setAccountReach(
        account: String,
        mode: AccountReachMode,
        expectedRevision: Long,
    ): ClientResult<AccountReachState> =
        ClientResult.Unavailable(ClientFeature.SETTINGS, UnavailableReason.UNSUPPORTED_BY_CORE)

    /** `call.settings.get`: whether 1:1 voice and video calls always route through the node's relay server. */
    suspend fun callAlwaysRelay(account: String): ClientResult<Boolean> =
        ClientResult.Unavailable(ClientFeature.SETTINGS, UnavailableReason.UNSUPPORTED_BY_CORE)

    /** `call.settings.set`: update whether 1:1 voice and video calls always route through the node's relay server. */
    suspend fun setCallAlwaysRelay(account: String, alwaysRelay: Boolean): ClientResult<Boolean> =
        ClientResult.Unavailable(ClientFeature.SETTINGS, UnavailableReason.UNSUPPORTED_BY_CORE)

    /** `account.app_lock.state` for [account]; an unknown state or a missing field is a failure, never a guess. */
    suspend fun appLockState(account: String): ClientResult<AppLockStatus> =
        ClientResult.Unavailable(ClientFeature.SETTINGS, UnavailableReason.UNSUPPORTED_BY_CORE)

    /**
     * `account.app_lock.configure`: [timeoutMs] is 0..86_400_000, zero meaning immediately. Every change goes through the
     * attended path, and the core asks for the code only when the change weakens the lock; [answer] supplies it (null
     * refuses). The caller reads the state again.
     */
    suspend fun configureAppLock(account: String, enabled: Boolean, timeoutMs: Long, answer: suspend () -> CharArray?): ClientResult<Unit> =
        ClientResult.Unavailable(ClientFeature.SETTINGS, UnavailableReason.UNSUPPORTED_BY_CORE)

    /**
     * `account.app_lock.lock` (Lock now): closes the fence and locks the session of [account], and the core announces it
     * with `account.app_lock.changed`. A refusal named `app_lock_disabled` means the lock is off. The caller reads the state again.
     */
    suspend fun lockApp(account: String): ClientResult<Unit> =
        ClientResult.Unavailable(ClientFeature.SETTINGS, UnavailableReason.UNSUPPORTED_BY_CORE)

    /** `account.app_lock.lifecycle` with `background`, `foreground` or `device_locked`; the reply carries the state now in force. */
    suspend fun appLockLifecycle(account: String, state: String): ClientResult<AppLockState> =
        ClientResult.Unavailable(ClientFeature.SETTINGS, UnavailableReason.UNSUPPORTED_BY_CORE)

    /**
     * `account.passphrase.rotate`: the SDK verifies [current] before it rekeys to [next]. Both arrays are
     * wiped before return; refusals carry the SDK's names as in [AccountAccessRepository.unlock].
     */
    suspend fun changeAccountCode(account: String, current: CharArray, next: CharArray): ClientResult<Unit>

    companion object {
        /** Thirty days (`MAX_BRANCH_LEASE_SECONDS`), the pairing lease duration across all clients. */
        const val DEFAULT_LEASE_SECONDS = 30L * 24 * 3600

        /** The longest app lock timeout the SDK accepts: one day. */
        const val MAX_APP_LOCK_TIMEOUT_MS = 86_400_000L
    }
}

/** Fallback repository for tests and previews that do not wire account security. */
object UnavailableAccountSecurityRepository : AccountSecurityRepository {
    private fun unavailable() = ClientResult.Unavailable(ClientFeature.SETTINGS, UnavailableReason.UNSUPPORTED_BY_CORE)
    override suspend fun beginPairing(account: String, displayName: String, leaseSeconds: Long, rendezvousQr: String?) = unavailable()
    override suspend fun pairingStatus(account: String, operationId: String, generation: ULong) = unavailable()
    override suspend fun confirmPairing(account: String, state: PairingState, match: Boolean) = unavailable()
    override suspend fun approvePairing(account: String, state: PairingState, approved: Boolean) = unavailable()
    override suspend fun cancelPairing(account: String, operationId: String, generation: ULong) = unavailable()
    override suspend fun requestPolicy(account: String) = unavailable()
    override suspend fun setRequestPolicy(account: String, policy: ContactRequestPolicy) = unavailable()
    override suspend fun changeAccountCode(account: String, current: CharArray, next: CharArray): ClientResult<Unit> {
        current.fill('\u0000')
        next.fill('\u0000')
        return unavailable()
    }
}
