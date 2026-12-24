// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.settings
import androidx.compose.runtime.Immutable
import kotlinx.collections.immutable.*
import org.ramflux.data.AccountDeleteMode
import org.ramflux.data.AccountReachState
import org.ramflux.data.AppLanguage
import org.ramflux.data.BiometricAvailability
import org.ramflux.data.ContactRequestPolicy
import org.ramflux.designsystem.*

enum class SettingsPage {
    GENERAL,
    ACCOUNT,
    DELETE_ACCOUNT,
    PRIVACY,
    APP_LOCK,
    DEVICES,
    PAIRING,
    APPEARANCE,
    LANGUAGE,
    DIAGNOSTICS,
    USERNAME
}

/** Authentication step inside [SettingsPage.DELETE_ACCOUNT]. */
enum class SettingsDeleteAuthStep { OVERVIEW, CODE_KEYPAD, RECOVERY_PHRASE }

/** State for permanent self-service account deletion (`account.delete`) and secondary device self-unlink (`device.unlink_self`). */
@Immutable data class SettingsAccountDelete(
    val capabilityLoaded: Boolean = false,
    val localDeviceIsPrimary: Boolean = false,
    val canDeleteAccount: Boolean = false,
    val mode: AccountDeleteMode = AccountDeleteMode.UNAVAILABLE,
    val unavailableReason: String? = null,
    val step: SettingsDeleteAuthStep = SettingsDeleteAuthStep.OVERVIEW,
    val codeDigits: Int = 0,
    val working: Boolean = false,
    val biometricAvailable: Boolean = false,
    val codeExhausted: Boolean = false,
    val biometricInvalidated: Boolean = false,
    val problem: UiText? = null
)

/** Where the username claim form stands: closed, the name step, or the recovery-phrase step. */
enum class SettingsUsernameStep { CLOSED, NAME, PHRASE }

/** The claim or change form. The recovery phrase is never held here: the view model takes it as typed. */
@Immutable data class SettingsUsernameClaim(
    val step: SettingsUsernameStep = SettingsUsernameStep.CLOSED,
    val name: String = "",
    val working: Boolean = false,
    val problem: UiText? = null,
    val outcome: UiText? = null
)

/** Where linking a new device stands on this phone (the inviting side). */
enum class PairingStep { IDLE, STARTING, INVITED, COMPARE, REVIEW, WORKING, ENDED }

/** How a pairing ended; [FAILED] carries the SDK's result code in [SettingsPairing.result]. */
enum class PairingEnd { COMPLETED, CANCELLED, EXPIRED, REJECTED, FAILED }

/**
 * Display state of a pairing. The invitation token is not here: it stays in erasable characters in the
 * view model and is drawn through [org.ramflux.designsystem.kit.KitQrCode] or
 * [org.ramflux.designsystem.kit.LtrSecretWords] only.
 */
@Immutable data class SettingsPairing(
    val step: PairingStep = PairingStep.IDLE,
    val expiresAt: Long? = null,
    /** Number of drawn invitation chunks; zero once the joining device has used it. */
    val invitationChunks: Int = 0,
    /** QR modules per side of the invitation; zero when there is none or it does not fit a QR code. */
    val invitationModules: Int = 0,
    /** The invitation is shown as numbered text chunks instead of the QR code. */
    val invitationAsText: Boolean = false,
    /** Increments whenever a scanned rendezvous QR fails retryably so the camera scanner re-arms. */
    val scanAttempt: Int = 0,
    /** True while a pairing ceremony was started by scanning a desktop rendezvous QR code. */
    val fromQrScan: Boolean = false,
    val emoji: ImmutableList<Int> = persistentListOf(),
    val peerName: String? = null,
    val peerDevice: String? = null,
    val capabilities: ImmutableList<String> = persistentListOf(),
    val leaseExpiresAt: Long? = null,
    /** The approval waits for the host confirmation. */
    val confirmApprove: Boolean = false,
    /** False once the ceremony enters its finishing phases where cancelling is hidden. */
    val canCancel: Boolean = true,
    val ended: PairingEnd? = null,
    val result: String? = null,
    val problem: UiText? = null
)

/** Contact request policy, open-account messaging reach, and 1:1 call relay policy (`call.settings.get` / `set`). */
@Immutable data class SettingsPrivacy(
    val policy: ContactRequestPolicy? = null,
    val loading: Boolean = false,
    val problem: UiText? = null,
    val reach: AccountReachState? = null,
    val reachLoading: Boolean = false,
    val reachProblem: UiText? = null,
    val callAlwaysRelay: Boolean? = null,
    val callAlwaysRelayLoading: Boolean = false,
    val callAlwaysRelayProblem: UiText? = null
)

/**
 * The app lock of the active account. [enabled] and [timeoutMs] are what the SDK last reported; [unavailable] disables
 * the page when the SDK cannot enforce the lock on this device, [problem] shows a refused change inline.
 */
@Immutable data class SettingsAppLock(
    val loaded: Boolean = false,
    val loading: Boolean = false,
    val enabled: Boolean = false,
    val timeoutMs: Long = APP_LOCK_TIMEOUTS.first(),
    val unavailable: UiText? = null,
    val problem: UiText? = null,
    /** The account-code sheet is on screen: a change that weakens the lock is waiting for the code. */
    val reauthOpen: Boolean = false,
    /** Digits typed into the sheet (the digits themselves stay in the view model). */
    val reauthDigits: Int = 0,
    /** The sheet is asking for a turn-off (true) or for a longer timeout (false). */
    val reauthTurnOff: Boolean = false,
    /** The last code was refused as wrong (`wrong_passphrase`). */
    val wrongCode: Boolean = false,
    /** The change was not confirmed in time, so core left the lock as it was. */
    val notChanged: Boolean = false,
    /** Seconds left of the code throttle core reported; weakening waits for it, and no sheet opens meanwhile. */
    val waitSecs: Long = 0L,
    /** Too many wrong codes: only recovery from the recovery phrase opens the account now. */
    val exhausted: Boolean = false,
    /** Hardware biometric availability reported by AndroidKeyStore / BiometricManager. */
    val biometricAvailability: BiometricAvailability = BiometricAvailability.UNAVAILABLE,
    /** True when the active account has a hardware-sealed biometric unlock slot on this device. */
    val biometricEnrolled: Boolean = false
)

/** The timeouts the app lock page offers, in milliseconds: zero is "immediately". */
val APP_LOCK_TIMEOUTS: List<Long> = listOf(0L, 60_000L, 300_000L, 900_000L, 3_600_000L)

/** The account-code change form; digits stay in the view model, the state only counts them. */
@Immutable data class SettingsCodeChange(
    val open: Boolean = false,
    val currentDigits: Int = 0,
    val nextDigits: Int = 0,
    /** Digits typed into "Repeat new account code"; [mismatch] is set when all six differ from the new code. */
    val repeatDigits: Int = 0,
    val mismatch: Boolean = false,
    val working: Boolean = false,
    val done: Boolean = false,
    val problem: UiText? = null
)

@Immutable data class SettingsThemeChoice(val id: String, val label: UiText)

/** One linked device; [label] is the name the account gave it, falling back to the localized device role when absent. */
@Immutable data class SettingsDevice(
    val id: String,
    val local: Boolean,
    val label: String? = null,
    val isPrimary: Boolean = false
)

@Immutable data class SettingsStatus(val sessions: UiText, val sync: UiText, val node: UiText, val lastRun: UiText)

/** In-app sanitized diagnostics export state on [SettingsPage.DIAGNOSTICS]. */
@Immutable data class SettingsDiagnosticsExport(
    val working: Boolean = false,
    val saved: Boolean = false,
    val problem: UiText? = null
)

@Immutable data class SettingsAvatar(
    val localPath: String? = null,
    val hasAvatar: Boolean = false,
    val working: Boolean = false,
    val confirmRemove: Boolean = false,
    val problem: UiText? = null
)

@Immutable data class SettingsState(
    val page: SettingsPage = SettingsPage.GENERAL,
    val accountId: String? = null,
    val accountLabel: String? = null,
    val avatar: SettingsAvatar = SettingsAvatar(),
    /** The open account's short id line (never the full id), shown under its name; null while no account is open. */
    val accountShortId: String? = null,
    /** This account's username, or why the directory cannot say (`username.status`); null until read. */
    val username: UiText? = null,
    /** Directory state reported by `username.status` (`committed`, `pending`, `aborted`, `empty`, or null if unavailable). */
    val usernameState: String? = null,
    /** Raw handle reported by `username.status` (without leading `@`), if any. */
    val usernameName: String? = null,
    /** Optional refusal/abort reason from `username.status`. */
    val usernameReason: String? = null,
    val usernameClaim: SettingsUsernameClaim = SettingsUsernameClaim(),
    val accountRequired: Boolean = false,
    val loading: Boolean = false,
    val selectedTheme: String? = null,
    val themes: ImmutableList<SettingsThemeChoice> = ThemeCatalog.themes.map {
        SettingsThemeChoice(it.id, uiText(it.nameRes))
    }.toPersistentList(),
    val savingTheme: Boolean = false,
    /** Follow-system first, then every language the app has resources for. */
    val languages: ImmutableList<AppLanguage> = persistentListOf(AppLanguage.SYSTEM),
    val selectedLanguage: AppLanguage = AppLanguage.SYSTEM,
    val savedLanguage: AppLanguage = AppLanguage.SYSTEM,
    val languageDraft: AppLanguage? = null,
    val savingLanguage: Boolean = false,
    val devices: ImmutableList<SettingsDevice> = persistentListOf(),
    val devicesLoaded: Boolean = false,
    val deviceProblem: UiText? = null,
    /** The device whose revocation waits for confirmation. */
    val confirmRevoke: String? = null,
    /** Sign-out or removal of the active account, waiting for confirmation. */
    val confirmExit: SettingsAccountExit? = null,
    /** The account the open confirmation acts on, fixed when it opened (id for the short id line, name as shown then). */
    val exitAccountId: String? = null,
    val exitAccountName: String? = null,
    /** The "I understand" box of the removal confirmation; it resets whenever the confirmation closes. */
    val exitUnderstood: Boolean = false,
    val status: SettingsStatus? = null,
    val diagnosticsExport: SettingsDiagnosticsExport = SettingsDiagnosticsExport(),
    /**
     * The active account is a restored account whose networking is pending and whose `account.status` reports
     * `local_device_authorized == false`: Settings offers networking recovery.
     */
    val networkingRecovery: Boolean = false,
    /** The networking recovery waits for the person to confirm that other devices may be signed out. */
    val confirmNetworkingRecovery: Boolean = false,
    val pairing: SettingsPairing = SettingsPairing(),
    val privacy: SettingsPrivacy = SettingsPrivacy(),
    val appLock: SettingsAppLock = SettingsAppLock(),
    val codeChange: SettingsCodeChange = SettingsCodeChange(),
    val accountDelete: SettingsAccountDelete = SettingsAccountDelete(),
    val statusProblem: UiText? = null,
    val problem: UiText? = null,
    val unavailable: UiText? = null
)

/** How the active account leaves this phone: signed out, removed locally, or unlinked (secondary device). */
enum class SettingsAccountExit { SIGN_OUT, REMOVE, UNLINK_SELF }

/**
 * True when the active account's local device is known to be a secondary (non-primary) device from
 * either account capability metadata (`account.list` / `account.status`) or the loaded device directory (`device.list`).
 */
val SettingsState.isLocalDeviceSecondary: Boolean
    get() = (accountDelete.capabilityLoaded && !accountDelete.localDeviceIsPrimary) ||
        (devicesLoaded && devices.any { it.local } && devices.none { it.local && it.isPrimary })

/** True when an unlocked account is open and this device is eligible to initiate device pairing. */
val SettingsState.canLinkNewDevice: Boolean
    get() = accountLabel != null && !isLocalDeviceSecondary
