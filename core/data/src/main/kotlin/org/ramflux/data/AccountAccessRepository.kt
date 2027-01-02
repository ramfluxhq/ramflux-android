// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow

/** How this device can initiate self-service account deletion (`account.status` / `account.list`). */
enum class AccountDeleteMode(val wire: String) {
    PRIMARY_REAUTH("primary_reauth"),
    RECOVERY_PHRASE_ONLY("recovery_phrase_only"),
    UNAVAILABLE("unavailable");

    companion object {
        fun fromWire(value: String?): AccountDeleteMode = entries.firstOrNull { it.wire == value } ?: UNAVAILABLE
    }
}

/** Authentication mode passed to `account.delete`. */
enum class AccountDeleteAuthMode(val wire: String) {
    REAUTH("reauth"),
    RECOVERY_PHRASE("recovery_phrase"),
}

/** Self-service account deletion capability reported by Core. */
data class AccountDeleteCapability(
    val localDeviceIsPrimary: Boolean = false,
    val canDeleteAccount: Boolean = false,
    val mode: AccountDeleteMode = AccountDeleteMode.UNAVAILABLE,
    val unavailableReason: String? = null,
)

/** Metadata is ordinary display information; credentials and ceremony replies never cross Data. */
/** One account on this device as the SDK's `account.list` reports it, open or locked; [label] is its display name. */
data class AccountSummary(
    val id: String,
    val label: String?,
    val unlocked: Boolean,
    val state: String,
    val localDeviceIsPrimary: Boolean = false,
    val canDeleteAccount: Boolean = false,
    val accountDeleteMode: AccountDeleteMode = AccountDeleteMode.UNAVAILABLE,
    val accountDeleteUnavailableReason: String? = null,
)
data class AccountCatalog(val accounts: List<AccountSummary>, val activeId: String?)
enum class AccountSetupAction { CREATE, RECOVER, PAIR, SHOW_PHRASE, CHECK_PHRASE, LOCAL_UNLOCK }
interface AccountAccessRepository {
    /** Increments after a successful switch. Unlock publishes through that switch. */
    val revisions: Flow<Int>
        get() = emptyFlow()

    suspend fun list(): ClientResult<AccountCatalog>

    /**
     * The display name [list] last reported for [id] in this process, or null. Core leaves the name out of an app-locked
     * account's row, so the lock cover and its remove dialog name the account they are bound to from this. Memory only:
     * never persisted or logged, keyed by the account id, dropped when the account leaves the list or is removed.
     */
    fun knownLabel(id: String): String? = null

    /**
     * Most recently confirmed unlocked active account in this process, or null when locked, signed out, or unknown.
     * Used strictly for cached-first first-frame display; authoritative reads still verify through [list].
     */
    fun cachedActiveAccount(): AccountSummary? = null

    suspend fun select(id: String): ClientResult<Unit>
    suspend fun setup(action: AccountSetupAction): ClientResult<Unit>

    /**
     * A locked account stays locked until this call with its six-digit account code. The code array
     * is wiped before return. Refusals carry the SDK's names (see [accountCodeRefusal]) and waits.
     */
    suspend fun unlock(id: String, code: CharArray): ClientResult<Unit> {
        code.fill('\u0000')
        return ClientResult.Unavailable(ClientFeature.ONBOARDING, UnavailableReason.CUSTODY_PROVIDER_REQUIRED)
    }

    /** Explicit lock: closes the account's data; only its account code opens it again on this device. */
    suspend fun lock(id: String): ClientResult<Unit> =
        ClientResult.Unavailable(ClientFeature.ONBOARDING, UnavailableReason.CUSTODY_PROVIDER_REQUIRED)

    /**
     * Whether the SDK reports the account's networking as `live` now (`account.status`). A newly created account
     * starts pending and turns live once its node session is established.
     */
    suspend fun networkingLive(id: String): ClientResult<Boolean> =
        ClientResult.Unavailable(ClientFeature.ONBOARDING, UnavailableReason.CUSTODY_PROVIDER_REQUIRED)

    /**
     * Whether `account.status` reports this device authorized for the account (`local_device_authorized`); null when the
     * reply leaves it out. A restored account reads false until phrase recovery gives this phone new keys.
     */
    suspend fun localDeviceAuthorized(id: String): ClientResult<Boolean?> =
        ClientResult.Unavailable(ClientFeature.ONBOARDING, UnavailableReason.CUSTODY_PROVIDER_REQUIRED)

    /**
     * Whether one `account.status` read reports a restored account that needs networking recovery: networking pending and
     * `local_device_authorized` exactly false.
     */
    suspend fun networkingRecoveryNeeded(id: String): ClientResult<Boolean> =
        ClientResult.Unavailable(ClientFeature.ONBOARDING, UnavailableReason.CUSTODY_PROVIDER_REQUIRED)

    /**
     * Signs the account out on this phone (`account.sign_out`): the host's account-scoped stores are erased first, then
     * the SDK closes the account like a lock; only its account code opens it again.
     */
    suspend fun signOut(id: String): ClientResult<Unit> =
        ClientResult.Unavailable(ClientFeature.ONBOARDING, UnavailableReason.CUSTODY_PROVIDER_REQUIRED)

    /**
     * Removes the account and all its local data from this phone (`account.remove_local`, confirmed by the account id):
     * the host's account-scoped stores, then the SDK's keys, database and custody record. Nothing is sent to the node.
     */
    suspend fun removeLocal(id: String): ClientResult<Unit> =
        ClientResult.Unavailable(ClientFeature.ONBOARDING, UnavailableReason.CUSTODY_PROVIDER_REQUIRED)

    /** Reads `account.status` deletion capability fields for [id]. */
    suspend fun deleteCapability(id: String): ClientResult<AccountDeleteCapability> =
        ClientResult.Unavailable(ClientFeature.SETTINGS, UnavailableReason.UNSUPPORTED_BY_CORE)

    /**
     * Permanently deletes the account via `account.delete` (`auth_mode = "reauth"` or `"recovery_phrase"`).
     * Local stores, push routes, and biometrics are purged strictly AFTER the SDK returns Ok.
     */
    suspend fun deleteAccount(
        id: String,
        authMode: AccountDeleteAuthMode,
        answer: suspend () -> CharArray?,
    ): ClientResult<Unit> =
        ClientResult.Unavailable(ClientFeature.SETTINGS, UnavailableReason.UNSUPPORTED_BY_CORE)

    /**
     * Stateless recovery-phrase account deletion (`account.delete_with_recovery`, `account_id = null`).
     * [phrase] is erased on every path.
     */
    suspend fun deleteAccountWithRecovery(homeNodeId: String, phrase: CharArray): ClientResult<Unit> {
        phrase.fill('\u0000')
        return ClientResult.Unavailable(ClientFeature.ONBOARDING, UnavailableReason.UNSUPPORTED_BY_CORE)
    }

    /**
     * Unlinks this secondary device from [id] via `device.unlink_self`.
     * Local stores, push routes, and biometrics are purged strictly AFTER the SDK returns Ok.
     */
    suspend fun unlinkSelf(id: String, allowOfflineForceLocal: Boolean = false): ClientResult<Unit> =
        ClientResult.Unavailable(ClientFeature.SETTINGS, UnavailableReason.UNSUPPORTED_BY_CORE)

    /**
     * One item per account a screen removed from this device: the display name its confirmation showed, or null when it
     * showed the neutral word. The app draws the notice in its own window above the destination (the picker or
     * onboarding), so it survives the removing screen going away. Memory only: never persisted or logged.
     */
    val removedNotices: Flow<String?>
        get() = emptyFlow()

    /** Posts the removal notice for an account the caller has just removed with [removeLocal]. */
    fun announceRemoved(name: String?) = Unit
}
