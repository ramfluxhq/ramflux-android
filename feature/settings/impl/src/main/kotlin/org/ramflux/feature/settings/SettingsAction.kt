// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.settings

import androidx.fragment.app.FragmentActivity
import org.ramflux.data.BiometricPromptCopy

sealed interface SettingsAction {
    data class Language(val language: org.ramflux.data.AppLanguage) : SettingsAction
    data object ApplyLanguage : SettingsAction
    data object Refresh : SettingsAction
    data object Back : SettingsAction
    data object OpenAccount : SettingsAction
    data object Permissions : SettingsAction
    data object Delivery : SettingsAction
    data object MyCard : SettingsAction
    data object Connections : SettingsAction
    data object Backup : SettingsAction
    data object Storage : SettingsAction
    data class Page(val page: SettingsPage) : SettingsAction
    data class Theme(val id: String?) : SettingsAction

    /** Asks for confirmation; nothing is revoked until [ConfirmRevoke]. */
    data class Revoke(val id: String) : SettingsAction
    data object ConfirmRevoke : SettingsAction
    data object CancelRevoke : SettingsAction

    /** Explicit lock: only the account code opens the account again on this phone. */
    data object Lock : SettingsAction

    /** Asks for confirmation; nothing leaves the phone until [ConfirmAccountExit]. */
    data class AccountExit(val exit: SettingsAccountExit) : SettingsAction
    data object ConfirmAccountExit : SettingsAction
    data class ExitUnderstood(val checked: Boolean) : SettingsAction
    data object CancelAccountExit : SettingsAction

    /** Linking a new device: this phone scans a desktop QR (primary) or shows an invitation QR (fallback). */
    data object StartPairing : SettingsAction
    class ScanPairingQr(val payload: String) : SettingsAction {
        override fun toString(): String = "ScanPairingQr(<redacted>)"
    }
    data object InvalidPairingQr : SettingsAction
    data object RestartPairingScan : SettingsAction
    data class InvitationAsText(val text: Boolean) : SettingsAction
    data class ComparePairing(val match: Boolean) : SettingsAction
    data object ApprovePairing : SettingsAction
    data object ConfirmApprovePairing : SettingsAction
    data object DeclinePairing : SettingsAction
    data object CancelPairing : SettingsAction

    data class RequestPolicy(val policy: org.ramflux.data.ContactRequestPolicy) : SettingsAction

    /** Toggles open-account messaging reach (`account.reach.set`). */
    data class AccountReach(val open: Boolean) : SettingsAction

    /** Toggles relay-only mode for 1:1 voice and video calls (`call.settings.set`). */
    data class CallAlwaysRelay(val enabled: Boolean) : SettingsAction

    /** Opens the claim form (claim or change of the account's @username). */
    data object OpenUsernameClaim : SettingsAction

    data class UsernameName(val text: String) : SettingsAction

    /** Name step done: moves to the recovery-phrase step. */
    data object UsernameNext : SettingsAction

    data object CancelUsername : SettingsAction

    /** The recovery phrase as typed. The view model erases [phrase] at once; it is never stored or logged. */
    class ClaimUsername(val phrase: CharArray) : SettingsAction

    /** Switches the app lock on or off for the active account; only the account code opens it again. */
    data class SetAppLock(val enabled: Boolean) : SettingsAction

    /** The time away after which the app lock applies (one of [APP_LOCK_TIMEOUTS]). */
    data class AppLockTimeout(val timeoutMs: Long) : SettingsAction

    data object OpenCodeChange : SettingsAction

    /** One typed digit (or deletion with null) of the current or the new account code. */
    data class CodeDigit(val next: Boolean, val digit: Char?) : SettingsAction

    /** One typed digit (or deletion with null) of the repeated new account code. */
    data class RepeatDigit(val digit: Char?) : SettingsAction
    data object SubmitCodeChange : SettingsAction
    data object CloseCodeChange : SettingsAction

    /** One typed digit (or deletion with null) of the account code the weakening sheet asks for. */
    data class ReauthDigit(val digit: Char?) : SettingsAction
    data object SubmitReauth : SettingsAction

    /** Opens the recovery-phrase restore of the active account (after too many wrong codes). */
    data object RecoverAccount : SettingsAction

    /**
     * Asks to recover the networking of a restored active account (networking pending, this device not authorized);
     * [ConfirmRecoverNetworking] then starts the phrase recovery ceremony, which may sign out the account's other devices.
     */
    data object RecoverNetworking : SettingsAction
    data object ConfirmRecoverNetworking : SettingsAction
    data object DismissRecoverNetworking : SettingsAction
    data object CancelReauth : SettingsAction

    /** Own profile avatar actions (`profile.avatar.set` / `profile.avatar.remove`). */
    data object PickAvatar : SettingsAction
    class UploadAvatar(val rawImageBytes: ByteArray) : SettingsAction
    data object AvatarReadFailed : SettingsAction
    data object RequestRemoveAvatar : SettingsAction
    data object ConfirmRemoveAvatar : SettingsAction
    data object CancelRemoveAvatar : SettingsAction

    /** Self-service permanent account deletion (`account.delete`). */
    data object OpenDeleteAccount : SettingsAction
    class DeleteAccountWithBiometrics(val activity: FragmentActivity, val copy: BiometricPromptCopy) : SettingsAction
    data object DeleteAccountUseCode : SettingsAction
    data object DeleteAccountUsePhrase : SettingsAction
    data class DeleteCodeDigit(val digit: Char?) : SettingsAction
    data object SubmitDeleteWithCode : SettingsAction
    class SubmitDeleteWithPhrase(val phrase: CharArray) : SettingsAction
    data object CancelDeleteAuth : SettingsAction

    /** Sanitized diagnostics export (`diag.snapshot`, `diag.export`, and allowlisted networking telemetry). */
    data object ExportDiagnostics : SettingsAction
    data object DiagnosticsExportSaved : SettingsAction
    data object DiagnosticsExportCancelled : SettingsAction
    data object DiagnosticsExportFailed : SettingsAction
}
