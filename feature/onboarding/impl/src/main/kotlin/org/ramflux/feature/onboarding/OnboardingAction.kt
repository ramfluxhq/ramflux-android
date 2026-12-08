// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.onboarding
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
    data object Confirm : OnboardingAction
    data class SelectAccount(val id: String) : OnboardingAction

    /** The handler reads this buffer (the six-digit account code) once and erases it. */
    class SubmitUnlock(val code: ErasableBuffer) : OnboardingAction

    /** The code on a row's lock page was edited: a wrong-code line clears, as on the cover. */
    data object UnlockCodeEdited : OnboardingAction
    data class DisplayName(val value: String) : OnboardingAction
    data object BeginCreate : OnboardingAction
    data object PhraseSaved : OnboardingAction

    /** The confirm handler owns these buffers: it reads them once and erases them after the call returns. */
    class ConfirmChallenge(val words: List<ErasableBuffer>, val code: ErasableBuffer) : OnboardingAction

    /** Starts phrase recovery of an account whose data is on this phone. */
    data class BeginRecover(val accountId: String) : OnboardingAction

    /** Removes an account the SDK refuses to open, with its local data, from this phone (`account.remove_local`). */
    data class ForgetAccount(val accountId: String) : OnboardingAction

    /** The handler owns both buffers: it reads them once and erases them after the call returns. */
    class ConfirmRecover(val phrase: ErasableBuffer, val code: ErasableBuffer) : OnboardingAction

    /** Starts `device.pair.join`: the handler owns [token] and [code], reads them once, and erases them. */
    class SubmitJoinPairing(val token: ErasableBuffer, val code: ErasableBuffer, val displayName: String) : OnboardingAction

    /** Confirms or rejects the 7 SAS symbols during `device.pair.join`. */
    data class ConfirmJoinSas(val match: Boolean) : OnboardingAction

    /** Cancels an active `device.pair.join` ceremony or resets a terminal one back to the form. */
    data object CancelJoinPairing : OnboardingAction

    /** Continues into the newly linked account after `device.pair.join` completes. */
    data object ContinueJoined : OnboardingAction

    data object ContinueCreated : OnboardingAction
    data object Back : OnboardingAction
    data object RestoreBackup : OnboardingAction
}
