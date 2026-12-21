// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.onboarding

import android.app.Activity
import androidx.fragment.app.FragmentActivity
import org.ramflux.data.BiometricPromptCopy

sealed interface OnboardingAction {
    data object Refresh : OnboardingAction
    data class Page(val page: OnboardingPage) : OnboardingAction
    data class Address(val value: String) : OnboardingAction
    data class OperatorKey(val value: String) : OnboardingAction
    data object ReviewAddress : OnboardingAction
    data object Discover : OnboardingAction
    data class ChooseNode(val id: String) : OnboardingAction

    /** A built-in node: its address and operator key fill the form, then the address is reviewed as if typed. */
    data class ChooseBuiltin(val address: String) : OnboardingAction
    data object UseNode : OnboardingAction

    /** Finishes a node setup flow (returns to caller when pushed for connection setup, else returns to start). */
    data object FinishConnection : OnboardingAction
    data object Confirm : OnboardingAction
    data class SelectAccount(val id: String) : OnboardingAction

    /** The handler reads this buffer (the six-digit account code) once and erases it. */
    class SubmitUnlock(val code: ErasableBuffer) : OnboardingAction

    /** The code on a row's lock page was edited: a wrong-code line clears, as on the cover. */
    data object UnlockCodeEdited : OnboardingAction
    data class DisplayName(val value: String) : OnboardingAction
    data object BeginCreate : OnboardingAction

    /** Reveals the recovery phrase grid in place of the privacy veil. */
    data object RevealPhrase : OnboardingAction

    /** Masks the recovery phrase behind the privacy veil. */
    data object ConcealPhrase : OnboardingAction

    /** Lifecycle ON_PAUSE: masks the recovery phrase for app-switcher safety without cancelling ceremonies. */
    data object LifecyclePaused : OnboardingAction

    /** Lifecycle ON_STOP: revokes an unguarded recovery phrase and cancels the creation ceremony cleanly. */
    data object LifecycleStopped : OnboardingAction

    /** Restarts account creation after a non-code failure consumed the ceremony on PROTECT. */
    data object RestartCreate : OnboardingAction
    data object PhraseSaved : OnboardingAction

    /** Route B: save recovery phrase via OS Password Manager, auto-complete challenge, and advance to local protection. */
    class SavePhraseToPasswordManager(val activity: Activity) : OnboardingAction

    /** Taps a candidate chip in the imToken-style shuffled verification grid. */
    data class SelectChallengeChip(val chipIndex: Int) : OnboardingAction

    /** Taps a filled target slot to clear it during imToken-style verification. */
    data class ClearChallengeSlot(val slotIndex: Int) : OnboardingAction

    /** Pre-validates selected chips against the volatile buffer before advancing to local protection. */
    data object VerifyChallengeWords : OnboardingAction

    /** Route A: authenticates via hardware BiometricPrompt, generates a non-trivial 6-digit code, confirms with Core, and seals it. */
    class ProtectWithBiometrics(val activity: FragmentActivity, val copy: BiometricPromptCopy) : OnboardingAction

    /** Manual 6-digit account code submission on the local protection step after word verification. */
    class ProtectWithAccountCode(val code: ErasableBuffer, val repeat: ErasableBuffer? = null) : OnboardingAction

    /** Unlocks a locked account on LOCAL_UNLOCK using its hardware-sealed biometric credential. */
    class UnlockWithBiometrics(val activity: FragmentActivity, val copy: BiometricPromptCopy) : OnboardingAction

    /** Route B round-trip: fills recovery phrase from OS Password Manager into [target] erasable buffer. */
    class FillRecoveryFromPasswordManager(val activity: Activity, val target: ErasableBuffer) : OnboardingAction

    /** The confirm handler owns these buffers: it reads them once and erases them after the call returns. */
    class ConfirmChallenge(val words: List<ErasableBuffer>, val code: ErasableBuffer) : OnboardingAction

    /** Starts phrase recovery of an account whose data is on this phone. */
    data class BeginRecover(val accountId: String) : OnboardingAction

    /** Removes an account the SDK refuses to open, with its local data, from this phone (`account.remove_local`). */
    data class ForgetAccount(val accountId: String) : OnboardingAction

    /** The handler owns both buffers: it reads them once and erases them after the call returns. */
    class ConfirmRecover(val phrase: ErasableBuffer, val code: ErasableBuffer) : OnboardingAction

    /** Starts `device.pair.join`: the handler owns [token], [code], and [codeRepeat], reads them once, and erases them. */
    class SubmitJoinPairing(
        val token: ErasableBuffer,
        val code: ErasableBuffer,
        val displayName: String,
        val codeRepeat: ErasableBuffer? = null
    ) : OnboardingAction

    /** Confirms or rejects the 7 SAS symbols during `device.pair.join`. */
    data class ConfirmJoinSas(val match: Boolean) : OnboardingAction

    /** Cancels an active `device.pair.join` ceremony or resets a terminal one back to the form. */
    data object CancelJoinPairing : OnboardingAction

    /** Continues into the newly linked account after `device.pair.join` completes. */
    data object ContinueJoined : OnboardingAction

    data object ContinueCreated : OnboardingAction
    data object Back : OnboardingAction
    data object DismissCancelChallenge : OnboardingAction
    data object ConfirmCancelChallenge : OnboardingAction
    data object RestoreBackup : OnboardingAction

    /** Terms of Use & Community Safety checkbox during account creation. */
    data class SetTermsAccepted(val accepted: Boolean) : OnboardingAction

    /** Stateless recovery-phrase account deletion (`account.delete_with_recovery`). */
    data class SelectRecoveryDeleteNode(val nodeId: String) : OnboardingAction
    class SubmitRecoveryDelete(val phrase: ErasableBuffer) : OnboardingAction
}
