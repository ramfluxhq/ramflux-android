// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.onboarding
import androidx.compose.runtime.Immutable
import kotlinx.collections.immutable.*
import org.ramflux.designsystem.UiText
import org.ramflux.designsystem.uiText
import org.ramflux.feature.onboarding.impl.R
enum class OnboardingPage(val board: String, val title: UiText) {
    START("S01", uiText(R.string.ui_welcome_to_ramflux)),
    CONTINUE("S02", uiText(R.string.ui_get_started)),
    CONNECTION("S03", uiText(R.string.ui_choose_a_connection)),
    ADDRESS("S04", uiText(R.string.ui_add_a_node)),
    CHECKING("S05", uiText(R.string.ui_checking_the_address)),
    IDENTITY("S06", uiText(R.string.ui_check_node_identity)),
    CONNECTION_FAILED("S07", uiText(R.string.ui_unable_to_connect)),
    RESUME("S08", uiText(R.string.ui_continue_setup)),
    OFFLINE("S09", uiText(R.string.ui_connection_unavailable)),
    DEFAULT_NODE("S10", uiText(R.string.ui_use_this_node)),
    IDENTITY_CHANGED("S11", uiText(R.string.ui_node_identity_changed)),
    REFUSED("S12", uiText(R.string.ui_connection_refused)),
    SAVE_FAILED("S13", uiText(R.string.ui_unable_to_save)),
    REPAIR("S14", uiText(R.string.ui_review_your_connection)),
    CONFIRM("S15", uiText(R.string.ui_confirm_node_address)),
    SAVING("S16", uiText(R.string.ui_saving)),
    SAVED("S17", uiText(R.string.ui_node_saved)),
    WELCOME("S18", uiText(R.string.ui_your_identity_your_choice)),
    CREATE("S19", uiText(R.string.ui_create_an_account)),
    PHRASE("S20", uiText(R.string.ui_save_your_recovery_phrase)),
    CHALLENGE("S21", uiText(R.string.ui_check_your_phrase)),
    PROTECT("S26", uiText(R.string.ui_protect_this_device)),
    LOCAL_UNLOCK("S22", uiText(R.string.ui_protect_this_device)),
    CREATED("S23", uiText(R.string.ui_account_status)),
    PAIR("S24", uiText(R.string.ui_link_a_device)),
    RECOVER("S25", uiText(R.string.ui_recover_an_account)),
    DELETE_WITH_RECOVERY("S27", uiText(R.string.ui_delete_recovery_title))
}

@Immutable data class AccountItem(
    val id: String,
    /** The display name, or empty when it is not known; screens show "Account" then, never the id. */
    val label: String,
    val subtitle: UiText,
    val unlocked: Boolean,
    val active: Boolean = false
)

/** A node this build suggests ([label] comes from the checked-in node file). */
@Immutable data class BuiltinNodeItem(val address: String, val label: String)

@Immutable data class NodeItem(
    val id: String,
    val url: String,
    val keyChanged: Boolean,
    val isDefault: Boolean,
    val enabled: Boolean,
    val builtin: Boolean = false
)

@Immutable data class IdentityFacts(
    val id: String,
    val url: String,
    val fingerprint: String,
    val keyChanged: Boolean,
    val alreadyTrusted: Boolean = false
)
enum class OperatorKeyIssue { MISMATCH }
enum class OnboardingNoticeKind { ERROR, UNAVAILABLE, UNKNOWN_OUTCOME }

/**
 * [clearsOnEdit]: the notice answers the code just typed (a wrong or incomplete code) and ends when the code is edited.
 * [accountId]: the notice is about that account (a refused recovery); the recovery chooser draws it under that account's row.
 */
@Immutable data class OnboardingNotice(
    val message: UiText,
    val kind: OnboardingNoticeKind = OnboardingNoticeKind.ERROR,
    val clearsOnEdit: Boolean = false,
    val accountId: String? = null
)

/** A started phrase recovery: the account and its anchor (shown only inside the collapsed Details). */
@Immutable data class RecoveryFacts(val accountId: String, val anchor: String)

/** Networking of a newly created account: pending right after creation, live once its node session works. */
enum class CreatedNetworking { CONNECTING, LIVE, NOT_CONFIRMED }

/** Steps of joining an existing account from this device (`device.pair.join`). */
enum class JoinPairingStep { FORM, WAITING, COMPARE, COMPLETING, COMPLETED, ENDED }

@Immutable data class JoinPairingState(
    val step: JoinPairingStep = JoinPairingStep.FORM,
    val accountId: String? = null,
    val peerName: String? = null,
    val emoji: ImmutableList<Int> = persistentListOf(),
    val phase: UiText? = null,
    val result: UiText? = null,
    val canCancel: Boolean = true
)

@Immutable data class OnboardingState(
    val page: OnboardingPage = OnboardingPage.START,
    val accounts: ImmutableList<AccountItem> = persistentListOf(),
    val nodes: ImmutableList<NodeItem> = persistentListOf(),
    /** Built-in nodes not saved yet, offered on the connection page. */
    val builtinNodes: ImmutableList<BuiltinNodeItem> = persistentListOf(),
    val accountsLoaded: Boolean = false,
    val nodesLoaded: Boolean = false,
    val address: String = "",
    val operatorKey: String = "",
    val operatorKeyIssue: OperatorKeyIssue? = null,
    val normalizedOrigin: String? = null,
    val identity: IdentityFacts? = null,
    val selectedNode: NodeItem? = null,
    val busy: Boolean = false,
    /** Explicit localized progress description shown during long operations such as Argon2id key derivation. */
    val busyMessage: UiText? = null,
    val sessionReady: Boolean = false,
    val notice: OnboardingNotice? = null,
    val displayName: String = "",
    val phraseSlots: Int = 0,
    /** Whether the recovery phrase grid is currently revealed behind the privacy veil. */
    val phraseRevealed: Boolean = false,
    /** True when the recovery phrase was saved via OS Password Manager (Route B). */
    val phraseSavedToPasswordManager: Boolean = false,
    /** True when a non-code confirmation failure consumed the creation ceremony on PROTECT. */
    val protectCeremonyExpired: Boolean = false,
    val challengePositions: ImmutableList<Int> = persistentListOf(),
    /** Number of shuffled candidate chips held in the ViewModel's volatile buffer (zero word strings in state). */
    val challengeChipCount: Int = 0,
    /** Selected candidate chip indices for the three target positions, or null when empty. */
    val challengeSelectedChips: ImmutableList<Int?> = persistentListOf(),
    /** Target slot indices (0..2) that failed pre-submit validation so the user can fix them without burning Core's try. */
    val challengeMismatchedSlots: ImmutableSet<Int> = persistentSetOf(),
    /** True while asking the user to confirm before Back cancels the recovery-phrase challenge ceremony. */
    val confirmCancelChallenge: Boolean = false,
    /** Whether OS Password Manager save/load is available on this device. */
    val credentialStoreAvailable: Boolean = false,
    /** Whether hardware biometric protection is available for a new account on this device. */
    val biometricAvailable: Boolean = false,
    /** Whether the currently locked account on LOCAL_UNLOCK has a hardware biometric credential enrolled. */
    val unlockBiometricAvailable: Boolean = false,
    val createdAccountId: String? = null,
    /** The created account's networking as `account.status` reports it while the completion step is shown. */
    val createdNetworking: CreatedNetworking? = null,
    val recovery: RecoveryFacts? = null,
    /** Set when the SDK says only phrase recovery opens this account now. */
    val recoverAccountId: String? = null,
    /** The account the code page unlocks, shown there by name. */
    val unlockAccountId: String? = null,
    /** The code page was opened from a row of "Your accounts": it offers "Back to accounts". */
    val unlockFromList: Boolean = false,
    /** Set when the SDK refused to open a locked account for a reason other than the code; it can then be removed. */
    val forgetAccountId: String? = null,
    /** The throttle wait of the code page, counted down each second; the code field and Unlock are disabled meanwhile. */
    val unlockWaitSecs: Long = 0L,
    /** Counts the waits of the code page that started: a wait is announced once, when it starts. */
    val unlockWaitStarts: Int = 0,
    /** Active `device.pair.join` onboarding ceremony state. */
    val pairing: JoinPairingState = JoinPairingState(),
    /** Explicit acceptance of Terms of Use, Community Safety, Privacy Policy acknowledgement, and minimum age before creating an account. */
    val termsAccepted: Boolean = false,
    /** Selected trusted home node id for stateless `account.delete_with_recovery`. */
    val recoveryDeleteNodeId: String? = null,
    /** True after `account.delete_with_recovery` returns Ok. */
    val recoveryDeleteDone: Boolean = false
)
