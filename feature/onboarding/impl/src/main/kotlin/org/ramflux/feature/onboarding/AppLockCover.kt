// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.onboarding

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.fragment.app.FragmentActivity
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.ramflux.data.AccountAccessRepository
import org.ramflux.data.AccountCode
import org.ramflux.data.AccountCodeRefusal
import org.ramflux.data.AccountSecurityRepository
import org.ramflux.data.AccountSessionTerminationKind
import org.ramflux.data.AppLockPhase
import org.ramflux.data.BiometricAvailability
import org.ramflux.data.BiometricPromptCopy
import org.ramflux.data.BiometricUnlockStore
import org.ramflux.data.BiometricUnsealResult
import org.ramflux.data.ClientPhase
import org.ramflux.data.ClientProblem
import org.ramflux.data.ClientResult
import org.ramflux.data.ClientSessionRepository
import org.ramflux.data.ClientSnapshot
import org.ramflux.data.UnavailableBiometricUnlockStore
import org.ramflux.data.accountCodeRefusal
import org.ramflux.data.appLockCovers
import org.ramflux.data.appLockPageShown
import org.ramflux.data.clientDebugEvent
import org.ramflux.designsystem.AppLockCoverFocus
import org.ramflux.designsystem.LocalAppLockCoverFocus
import org.ramflux.designsystem.LocalInAppLockCover
import org.ramflux.designsystem.LocalRFTheme
import org.ramflux.designsystem.UiText
import org.ramflux.designsystem.focusTrap
import org.ramflux.designsystem.kit.KitButton
import org.ramflux.designsystem.kit.KitButtonKind
import org.ramflux.designsystem.kit.KitIcon
import org.ramflux.designsystem.kit.kitFormColumn
import org.ramflux.designsystem.render
import org.ramflux.designsystem.uiText
import org.ramflux.feature.onboarding.impl.R

/**
 * What the app-lock cover shows: [phase] decides the cover, [busy] and [notice] belong to the code entry. [waitSecs] is the
 * throttle wait core reported (the field is disabled meanwhile), [exhausted] routes to recovery from the recovery phrase.
 */
data class AppLockCoverState(
    val phase: AppLockPhase = AppLockPhase.OPEN,
    /** While LOCKED: the only account's own lock page at the root of the app, not the cover. */
    val page: Boolean = false,
    val busy: Boolean = false,
    val notice: UiText? = null,
    val waitSecs: Long = 0L,
    val exhausted: Boolean = false,
    /** The locked account whose recovery phrase the cover shows in place of the code form; null while the code form shows. */
    val recoveryAccount: String? = null,
    /** Why the recovery went back to its first step (phrase mismatch, expired, failed); shown above the form. */
    val recoveryNotice: UiText? = null,
    /** The phrase was accepted and core granted one code try after the wait: the countdown reads as that. */
    val phraseAccepted: Boolean = false,
    /**
     * The next code is the one try core granted after the accepted phrase: a wrong code there is the recovery's wrong code
     * and shows its notice above the exhausted title. Ends with that try or with the lock.
     */
    val grantedTry: Boolean = false,
    /** The locked account's own display name, read for [nameFor] only; [name] is null while it is unread or not this lock's. */
    val nameFor: String? = null,
    val name: String? = null,
    /** The account the lock applies to now; the cover draws [name] only when it is the account [nameFor] names. */
    val accountId: String? = null,
    /** The remove-from-this-device confirmation is open for [removeId]; [removeName] is its display name if known. */
    val removeOpen: Boolean = false,
    val removeId: String? = null,
    val removeName: String? = null,
    val removing: Boolean = false,
    val removeFailed: Boolean = false,
    /**
     * Counts refusal events of the code form and of the in-cover recovery: each one is announced to screen readers and
     * brought into view, also when its text repeats the previous one.
     */
    val refusals: Int = 0,
    /** Counts the waits that started: a wait is announced once when it starts, never on each tick of its countdown. */
    val waitStarts: Int = 0,
    /** Whether a hardware biometric credential is enrolled for [accountId] on this device. */
    val biometricAvailable: Boolean = false,
    /** How many local accounts exist on this device, read alongside [name] to choose the cover exit label. */
    val accountCount: Int = 0
)

/**
 * The app-lock cover. It follows the session's app-lock phase: nothing while OPEN, a blank cover with a retry while
 * the lock state is UNKNOWN, and the account-code lock screen while LOCKED. It shows the locked account's own display name,
 * initial and short id line and nothing else of the account: the
 * name is read from the account list for the lock's account id only, bound to that id, and never logged. It has no skip
 * action: only the six-digit account code opens it, or the confirmed removal of the locked account from this device.
 */
@HiltViewModel
class AppLockViewModel @Inject constructor(
    private val accounts: AccountAccessRepository,
    private val security: AccountSecurityRepository,
    private val session: ClientSessionRepository,
    private val biometrics: BiometricUnlockStore = UnavailableBiometricUnlockStore
) : ViewModel() {
    private val local = MutableStateFlow(AppLockCoverState())
    private var waitJob: Job? = null

    /** The account the open confirmation was raised for; confirm removes it only while it is still the locked account. */
    private var removeTarget: String? = null

    /**
     * One item (the removed account's display name, or null) after an account was removed from this device, here or in
     * Settings; the cover draws the notice above the destination.
     */
    val removed = accounts.removedNotices
    val sessionNotices = session.sessionNotices

    init {
        // Any account change (unlock, switch, lock, sign-out) can change which account the lock applies to.
        viewModelScope.launch { accounts.revisions.collect { session.recheckAppLock() } }
        // The wait, the exhausted route, the notice and an in-cover recovery belong to one lock. They end when the app goes
        // to the background, when the lock lifts or when it names another account; the next lock starts with the code form.
        viewModelScope.launch {
            var lockedAccount: String? = null
            var shownFor: String? = null
            session.status.collect { status ->
                val phase = status.coverPhase()
                if (status.suspended || phase != AppLockPhase.LOCKED || status.appLockAccount != lockedAccount) resetCover()
                lockedAccount = status.appLockAccount
                // Each time a lock is shown, the wait and the exhausted route are read from core again, so a return from
                // the background or a restart never re-enables the code field while core still refuses it.
                val showing = status.appLockAccount?.takeIf { !status.suspended && phase == AppLockPhase.LOCKED }
                if (showing != null && showing != shownFor) {
                    val hasBio = biometrics.availability() == BiometricAvailability.AVAILABLE &&
                        biometrics.isEnrolledForAccount(showing)
                    local.update { it.copy(biometricAvailable = hasBio) }
                    launch { readName(showing) }
                    launch { readThrottle(showing) }
                }
                shownFor = showing
            }
        }
    }

    /** Eager and computed from the session's current value, so a cover that was not subscribed still starts covered. */
    val state: StateFlow<AppLockCoverState> = combine(session.status, local) { status, screen ->
        // The name is drawn only for the account the lock names now: a late read for another account never shows.
        val account = status.appLockAccount
        screen.copy(
            phase = status.coverPhase(),
            page = status.appLockPageShown(),
            accountId = account,
            name = screen.name.takeIf { account != null && screen.nameFor == account }
        )
    }.stateIn(viewModelScope, SharingStarted.Eagerly, AppLockCoverState(phase = session.status.value.coverPhase(), notice = null))

    /** Shows the recovery-phrase restore of the locked account inside the cover; the code form stays behind it. */
    fun startRecovery() {
        val account = session.status.value.appLockAccount ?: return
        local.update { it.copy(recoveryAccount = account, notice = null) }
    }

    /** Back from the recovery: the code form shows again. */
    fun endRecovery() {
        local.update { it.copy(recoveryAccount = null) }
    }

    /**
     * A recovered account is opened by the normal path: the lock is read again, and the cover lowers only when core's state
     * says it lifted (never on the reply alone). If it still reads locked, the cover returns to its lock page.
     */
    fun recovered() {
        viewModelScope.launch {
            session.recheckAppLock()
            val status = session.status.value
            val account = status.appLockAccount
            if (status.coverPhase() == AppLockPhase.LOCKED && account != null) {
                local.update { it.copy(recoveryAccount = null, recoveryNotice = null) }
                readThrottle(account)
            }
        }
    }

    /**
     * A refused recovery confirmation. Core consumed the ceremony. A wait or a wrong code ends the recovery and reads core's
     * state again; a wrong phrase, an expiry or any other failure goes back to the first step (the form calls `begin` again).
     * Returns true when the recovery restarts.
     */
    fun recoveryRefused(refusal: AccountCodeRefusal?): Boolean {
        val account = session.status.value.appLockAccount
        if (local.value.recoveryAccount == null || account == null) return false
        when (refusal) {
            AccountCodeRefusal.RETRY_LATER -> {
                local.update {
                    it.copy(recoveryAccount = null, recoveryNotice = null, phraseAccepted = true, grantedTry = true, notice = null)
                }
                viewModelScope.launch { readThrottle(account) }
            }
            AccountCodeRefusal.WRONG_CODE -> {
                local.update {
                    it.copy(
                        recoveryAccount = null,
                        recoveryNotice = null,
                        notice = wrongCodeText(),
                        refusals = it.refusals + 1
                    )
                }
                viewModelScope.launch { readThrottle(account) }
            }
            AccountCodeRefusal.ATTEMPTS_EXHAUSTED -> {
                local.update { it.copy(recoveryAccount = null, recoveryNotice = null, notice = null) }
                viewModelScope.launch { readThrottle(account) }
            }
            else -> {
                val line = when (refusal) {
                    AccountCodeRefusal.RECOVERY_PHRASE_MISMATCH -> uiText(R.string.app_lock_phrase_wrong)
                    AccountCodeRefusal.RECOVERY_EXPIRED -> uiText(R.string.app_lock_recovery_expired)
                    else -> uiText(R.string.app_lock_unlock_failed)
                }
                local.update { it.copy(recoveryNotice = line, refusals = it.refusals + 1) }
                return true
            }
        }
        return false
    }

    /**
     * Reads the display name of the locked account from the account list. Only the row whose id is [account] is used, and
     * the result is stored with that id, so a lock that moved to another account meanwhile never shows this name. The list
     * asks core for the app-locked row's own name; when the list fails while the lock changes, the name this process last
     * listed for that same id stands in.
     */
    private suspend fun readName(account: String) {
        val catalog = (accounts.list() as? ClientResult.Ready)?.value
        val listed = catalog?.accounts?.firstOrNull { it.id == account }?.label
        val label = listed ?: accounts.knownLabel(account)
        local.update { it.copy(nameFor = account, name = label, accountCount = catalog?.accounts?.size ?: it.accountCount) }
    }

    /** The code form's notice ends when the person starts typing again. */
    fun edited() {
        if (local.value.notice != null) local.update { it.copy(notice = null) }
    }

    /**
     * Opens the remove-from-this-device confirmation of the locked account. The dialog names the account it was raised for:
     * the id and the display name are fixed here, and confirm removes that id only.
     */
    fun requestRemove() {
        val account = session.status.value.appLockAccount ?: return
        removeTarget = account
        val name = local.value.name.takeIf { local.value.nameFor == account }
        local.update { it.copy(removeOpen = true, removeId = account, removeName = name, removing = false, removeFailed = false) }
    }

    fun cancelRemove() {
        if (local.value.removing) return
        removeTarget = null
        local.update { it.copy(removeOpen = false, removeId = null, removeName = null, removeFailed = false) }
    }

    /**
     * Removes the locked account and its local data from this device. The account id is the lock's account, never typed;
     * on success the lock is read again, so the cover shows the next locked account or hands over to the picker or
     * onboarding. On failure nothing changed and the dialog says so.
     */
    fun confirmRemove() {
        if (!local.value.removeOpen || local.value.removing) return
        val account = removeTarget
        if (account == null || session.status.value.appLockAccount != account) {
            removeTarget = null
            local.update { it.copy(removeOpen = false, removeId = null, removeName = null, removeFailed = false) }
            return
        }
        val removedName = local.value.removeName
        local.update { it.copy(removing = true, removeFailed = false) }
        viewModelScope.launch {
            try {
                when (accounts.removeLocal(account)) {
                    is ClientResult.Ready -> {
                        resetCover()
                        // The lock is read again first, so the notice is drawn for the destination (another cover or none).
                        session.recheckAppLock()
                        accounts.announceRemoved(removedName)
                    }
                    else -> local.update { it.copy(removeFailed = true) }
                }
            } finally {
                local.update { it.copy(removing = false) }
            }
        }
    }

    /** Ends what the cover showed for the lock: the wait countdown, the exhausted route, the notice and any recovery. */
    private fun resetCover() {
        removeTarget = null
        waitJob?.cancel()
        waitJob = null
        local.update {
            it.copy(
                waitSecs = 0L, exhausted = false, notice = null, recoveryAccount = null, recoveryNotice = null,
                phraseAccepted = false, grantedTry = false, name = null, nameFor = null, removeOpen = false, removeId = null,
                removeName = null, removing = false, removeFailed = false, biometricAvailable = false
            )
        }
    }

    /** Reads the lock again, or reopens the session when it failed: an UNKNOWN cover answers with the next state read. */
    fun retry() {
        viewModelScope.launch {
            if (session.status.value.phase == ClientPhase.FAILED) session.foreground() else session.recheckAppLock()
        }
    }

    /** Unlocks the locked account using its hardware-sealed biometric credential. Zeroizes the unsealed code immediately. */
    fun unlockWithBiometrics(activity: FragmentActivity, copy: BiometricPromptCopy) {
        if (local.value.busy || local.value.waitSecs > 0L || local.value.exhausted) return
        val account = session.status.value.appLockAccount ?: return
        val granted = local.value.grantedTry
        local.update { it.copy(busy = true, notice = null, phraseAccepted = false, grantedTry = false) }
        viewModelScope.launch {
            try {
                when (val unsealed = biometrics.unsealAccountCode(activity, account, copy)) {
                    is BiometricUnsealResult.Unsealed -> {
                        try {
                            when (val result = accounts.unlock(account, unsealed.code)) {
                                is ClientResult.Ready -> {
                                    resetCover()
                                    session.recheckAppLock()
                                }
                                is ClientResult.Failed -> failed(account, result.problem, granted)
                                is ClientResult.Unavailable -> local.update {
                                    it.copy(
                                        notice = uiText(R.string.ui_this_action_is_not_available_in_this_version),
                                        refusals = it.refusals + 1
                                    )
                                }
                            }
                        } finally {
                            unsealed.code.fill('\u0000')
                        }
                    }
                    BiometricUnsealResult.Cancelled -> Unit
                    BiometricUnsealResult.Invalidated -> local.update {
                        it.copy(
                            biometricAvailable = false,
                            notice = uiText(R.string.ui_biometric_invalidated),
                            refusals = it.refusals + 1
                        )
                    }
                    BiometricUnsealResult.Unavailable -> local.update {
                        it.copy(
                            biometricAvailable = false,
                            notice = uiText(R.string.ui_biometric_unavailable),
                            refusals = it.refusals + 1
                        )
                    }
                    BiometricUnsealResult.Failed -> local.update {
                        it.copy(
                            notice = uiText(R.string.ui_biometric_failed),
                            refusals = it.refusals + 1
                        )
                    }
                }
            } finally {
                local.update { it.copy(busy = false) }
            }
        }
    }

    /** The typed code is wiped on every path; the SDK wipes the copy it receives. */
    fun unlock(code: ErasableBuffer) {
        val digits = code.snapshot()
        code.clear()
        // Debug trace only (a no-op in release): flags and the digit check, never the code.
        val busy = local.value.busy
        val wait = local.value.waitSecs
        val exhausted = local.value.exhausted
        val complete = AccountCode.complete(digits)
        clientDebugEvent("app_lock.unlock:busy.$busy.wait.$wait.exhausted.$exhausted.complete.$complete")
        if (local.value.busy || local.value.waitSecs > 0L || local.value.exhausted) {
            digits.fill('\u0000')
            return
        }
        if (!AccountCode.complete(digits)) {
            digits.fill('\u0000')
            local.update { it.copy(notice = uiText(R.string.ui_enter_the_account_code), refusals = it.refusals + 1) }
            return
        }
        // The granted try is spent by this code whatever core answers; a wrong one shows the recovery's notice (see [failed]).
        val granted = local.value.grantedTry
        local.update { it.copy(busy = true, notice = null, phraseAccepted = false, grantedTry = false) }
        viewModelScope.launch {
            try {
                // The locked account is not the active one: its id comes from the lock read, never from the active account.
                var account = session.status.value.appLockAccount
                if (account == null) {
                    // No known locked account: read the lock again rather than guess, then unlock once with the code
                    // still held here. If the read names no account the code is gone and the user types it again.
                    session.recheckAppLock()
                    account = session.status.value.appLockAccount
                    if (account == null) {
                        local.update { it.copy(notice = uiText(R.string.ui_enter_the_account_code), refusals = it.refusals + 1) }
                        return@launch
                    }
                }
                when (val result = accounts.unlock(account, digits)) {
                    is ClientResult.Ready -> {
                        resetCover()
                        session.recheckAppLock()
                    }
                    is ClientResult.Failed -> failed(account, result.problem, granted)
                    is ClientResult.Unavailable -> local.update {
                        it.copy(
                            notice = uiText(R.string.ui_this_action_is_not_available_in_this_version),
                            refusals = it.refusals + 1
                        )
                    }
                }
            } finally {
                digits.fill('\u0000')
                local.update { it.copy(busy = false) }
            }
        }
    }

    /**
     * A refused unlock. Only the typed `wrong_passphrase` reason reads as a wrong code; a throttle or an exhausted count
     * is read from core's state, so the wait is what core holds, and any other failure says so without a guess. [granted]
     * says the code was the one try core granted after the accepted recovery phrase.
     */
    private suspend fun failed(account: String, problem: ClientProblem, granted: Boolean) {
        val refusal = problem.accountCodeRefusal()
        clientDebugEvent("app_lock.unlock.failed:$refusal")
        when (refusal) {
            AccountCodeRefusal.WRONG_CODE -> {
                // One text for an ordinary wrong code and for the granted try, with the attempts left when core
                // reports them on the refusal.
                local.update { it.copy(notice = wrongCodeText(problem.codeAttemptsLeft), refusals = it.refusals + 1) }
                readThrottle(account)
                // The wrong code that spent the last of the ten tries shows the plain exhausted page (no stale line from the
                // code form). The granted try after the accepted phrase is the recovery's code check: its wrong code shows the
                // recovery's wrong-code notice above Recover on the exhausted page, so the person sees the code was refused.
                if (local.value.exhausted) {
                    local.update { it.copy(notice = if (granted) wrongCodeText() else null) }
                }
            }
            AccountCodeRefusal.RETRY_LATER -> readThrottle(account)
            AccountCodeRefusal.ATTEMPTS_EXHAUSTED -> local.update { it.copy(exhausted = true, notice = null) }
            else -> local.update {
                it.copy(
                    notice = refusal?.let { kind -> codeText(kind, problem.retryAfterSecs) }
                        ?: uiText(R.string.app_lock_unlock_failed),
                    refusals = it.refusals + 1
                )
            }
        }
    }

    /** Reads the state core holds now (exhausted or a throttle) and counts a wait down; the field stays disabled until it ends. */
    private suspend fun readThrottle(account: String) {
        val status = (security.appLockState(account) as? ClientResult.Ready)?.value
        val exhausted = status?.codeAttemptsExhausted
        val wait = status?.codeRetryAfterSecs
        clientDebugEvent("app_lock.throttle:exhausted.$exhausted.wait.$wait")
        status ?: return
        if (status.codeAttemptsExhausted) {
            waitJob?.cancel()
            waitJob = null
            local.update { it.copy(exhausted = true, waitSecs = 0L, phraseAccepted = false) }
            return
        }
        // The field returns only when core's state says the account is not exhausted.
        local.update { it.copy(exhausted = false) }
        val waitSecs = status.codeRetryAfterSecs?.takeIf { it > 0L } ?: return
        // One status line: the countdown replaces any notice, and the notice does not return when the wait ends. The wait is
        // announced once, here, where it starts.
        local.update { it.copy(notice = null, waitStarts = it.waitStarts + 1) }
        val deadline = System.nanoTime() + waitSecs * 1_000_000_000L
        waitJob?.cancel()
        waitJob = viewModelScope.launch {
            while (true) {
                val left = (deadline - System.nanoTime()).coerceAtLeast(0L)
                val secs = (left + 999_999_999L) / 1_000_000_000L
                local.update { it.copy(waitSecs = secs) }
                if (secs == 0L) {
                    local.update { it.copy(phraseAccepted = false) }
                    break
                }
                delay(1_000L)
            }
        }
    }
}

private fun ClientSnapshot.coverPhase(): AppLockPhase = when {
    phase == ClientPhase.OPEN -> appLock
    appLockCovers() -> AppLockPhase.UNKNOWN
    else -> AppLockPhase.OPEN
}

/**
 * Takes the system back while the cover is up. The dispatcher calls the callback registered last first, and a handler
 * that is composed once (enabled or not) keeps its first place in that order, so a chat opened after the app started
 * would win over it and pop its own stack under the cover. The handler therefore enters the composition only while the
 * cover is up: it registers when the cover rises, after every handler the shell composed before.
 */
@Composable
fun CoverBackGuard(covered: Boolean, onBack: () -> Unit) {
    if (covered) BackHandler(enabled = true, onBack = onBack)
}

private const val REMOVED_NOTICE_MILLIS = 5_000L

/**
 * The removed account's name for the removal notice, or null for the notice without a name. No name is shown while an
 * app-lock cover is up ([coverUp]): above a locked account's cover only that account's own identity may appear.
 */
fun removalNoticeName(name: String?, coverUp: Boolean): String? = name?.takeIf { it.isNotBlank() && !coverUp }

/**
 * The cover for the app lock. Callers draw it above the shell, so the shell keeps its navigation state underneath. With
 * [asPage] it is instead the only account's own lock page, drawn by the start screens at the root
 * of the app: the same lock anatomy plus the quiet [onAddAccount], and the window cover draws nothing meanwhile.
 */
@Composable
fun AppLockCover(
    vm: AppLockViewModel = hiltViewModel(),
    asPage: Boolean = false,
    onAddAccount: () -> Unit = {},
    onExitCover: (() -> Unit)? = null,
    accountCount: Int = 0
) {
    val theme = LocalRFTheme.current
    val ui by vm.state.collectAsStateWithLifecycle()
    val resolvedAccountCount = if (accountCount > 0) accountCount else ui.accountCount
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val pageUp = ui.page && ui.phase == AppLockPhase.LOCKED
    val phase = when {
        asPage -> if (pageUp) AppLockPhase.LOCKED else AppLockPhase.OPEN
        pageUp -> AppLockPhase.OPEN
        else -> ui.phase
    }
    // While the cover is up, back does not pop the shell's stack underneath it. It only hides the keyboard: the typed
    // code stays in the entry. The root lock page has no stack underneath: back leaves the app as on any root page.
    if (!asPage) CoverBackGuard(covered = phase != AppLockPhase.OPEN) { keyboard?.hide() }
    val code = remember { ErasableBuffer() }
    LaunchedEffect(phase) {
        if (phase != AppLockPhase.OPEN) {
            // The cover rises with the keyboard and focus released: nothing typed elsewhere reaches the shell.
            focus.clearFocus(force = true)
            keyboard?.hide()
        }
    }
    val recovering = ui.recoveryAccount
    // The removal notice (from this cover or from Settings) is drawn in this window, above the destination (the picker or
    // onboarding): it outlives the cover going down and the Settings page leaving, and unlike a system toast it belongs to
    // the screen the app lands on. The name is held in this composition only.
    val resources = LocalResources.current
    // While any cover is up the notice does not name the removed account (the cover shows only its own account), so the
    // text is decided at draw time from the cover's current phase.
    var removedShown by remember { mutableStateOf(false) }
    var removedName by remember { mutableStateOf<String?>(null) }
    var sessionTermination by remember { mutableStateOf<AccountSessionTerminationKind?>(null) }
    // Only the window's cover collects the notices: the root lock page goes away with the removal it confirms.
    if (!asPage) {
        LaunchedEffect(vm) {
            vm.removed.collectLatest { name ->
                sessionTermination = null
                removedName = name
                removedShown = true
                delay(REMOVED_NOTICE_MILLIS)
                removedShown = false
                removedName = null
            }
        }
        LaunchedEffect(vm) {
            vm.sessionNotices.collectLatest { notice ->
                removedShown = false
                removedName = null
                sessionTermination = notice.kind
                delay(REMOVED_NOTICE_MILLIS)
                sessionTermination = null
            }
        }
    }
    val removedText = when {
        sessionTermination != null -> resources.getString(
            when (sessionTermination) {
                AccountSessionTerminationKind.DELETED -> R.string.ui_account_deleted_notice
                AccountSessionTerminationKind.REMOTE_DELETED -> R.string.ui_account_remote_deleted_notice
                AccountSessionTerminationKind.UNLINKED -> R.string.ui_device_unlinked_notice
                null -> R.string.ui_account_removed_unnamed
            }
        )
        !removedShown -> null
        else -> removalNoticeName(removedName, phase != AppLockPhase.OPEN)?.let { resources.getString(R.string.ui_account_removed, it) }
            ?: resources.getString(R.string.ui_account_removed_unnamed)
    }
    if (ui.removeOpen && phase == AppLockPhase.LOCKED) {
        // The cover's own window: it is shown while the cover is up.
        CompositionLocalProvider(LocalInAppLockCover provides true) {
            RemoveAccountDialog(
                ui.removeName,
                ui.removeId,
                ui.removing,
                ui.removeFailed,
                onConfirm = vm::confirmRemove,
                onDismiss = vm::cancelRemove
            )
        }
    }
    when (phase) {
        AppLockPhase.OPEN -> Unit
        AppLockPhase.UNKNOWN -> CoverSurface {
            KitButton(
                stringResource(R.string.app_lock_retry),
                { vm.retry() },
                Modifier.fillMaxWidth(),
                tag = "app-lock-retry"
            )
        }
        AppLockPhase.LOCKED -> {
            if (recovering != null) {
                LockRecovery(
                    recovering,
                    name = ui.name.takeIf { ui.accountId == recovering },
                    notice = ui.recoveryNotice,
                    onBack = vm::endRecovery,
                    onRecovered = vm::recovered,
                    onRefused = vm::recoveryRefused,
                    refusals = ui.refusals
                )
            } else {
                CoverSurface {
                    Column(verticalArrangement = Arrangement.spacedBy(theme.gap.dp)) {
                        // Name, short id line and state: the same row on the code form and the exhausted page.
                        AccountIdentity(
                            ui.name,
                            status = stringResource(R.string.ui_locked),
                            accountId = ui.accountId,
                            nameTag = "app-lock-name",
                            statusTag = "app-lock-status"
                        )
                        if (ui.exhausted) {
                            // No code field after too many wrong codes: recover with the phrase, or remove the account here.
                            // The page is the terminal state itself: its title, the body in the secondary tone, then the
                            // actions. Recover is the only filled action; Remove is the quiet destructive text.
                            Text(
                                stringResource(R.string.app_lock_exhausted_title),
                                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                                modifier = Modifier.semantics { heading() }.testTag("app-lock-exhausted")
                            )
                            Text(
                                stringResource(R.string.app_lock_exhausted_body),
                                style = MaterialTheme.typography.bodyMedium,
                                color = theme.secondary
                            )
                            // The recovery's wrong code (the one further try after an accepted phrase) is one status line
                            // directly above Recover; it clears when the recovery starts again.
                            RefusalGroup(ui.notice?.let { StatusEvent.Refusal(ui.refusals) }) {
                                ui.notice?.let { StatusLine(it.render(), tag = "app-lock-notice", announce = ui.refusals) }
                                KitButton(
                                    stringResource(R.string.app_lock_restore),
                                    { vm.startRecovery() },
                                    Modifier.fillMaxWidth(),
                                    tag = "app-lock-restore"
                                )
                            }
                            KitButton(
                                stringResource(R.string.app_lock_remove),
                                { vm.requestRemove() },
                                Modifier.fillMaxWidth(),
                                kind = KitButtonKind.QuietDestructive,
                                tag = "app-lock-remove"
                            )
                            if (asPage) {
                                AddAnotherAccount(onAddAccount)
                            } else if (onExitCover != null && !ui.removeOpen) {
                                CoverExitButton(
                                    resolvedAccountCount,
                                    enabled = !ui.busy && !ui.removing,
                                    onExit = onExitCover
                                )
                            }
                        } else {
                            val waiting = ui.waitSecs > 0L
                            val context = LocalContext.current
                            val fragmentActivity = remember(context) { context.findFragmentActivity() }
                            val showBiometric = ui.biometricAvailable && fragmentActivity != null && !waiting
                            if (showBiometric) {
                                val promptTitle = stringResource(R.string.ui_biometric_prompt_unlock_title)
                                val promptSubtitle = stringResource(R.string.ui_biometric_prompt_unlock_subtitle)
                                val promptNegative = stringResource(R.string.ui_biometric_prompt_negative)
                                KitButton(
                                    stringResource(R.string.ui_biometric_unlock),
                                    {
                                        vm.unlockWithBiometrics(
                                            fragmentActivity,
                                            BiometricPromptCopy(promptTitle, promptSubtitle, promptNegative)
                                        )
                                    },
                                    Modifier.fillMaxWidth(),
                                    enabled = !ui.busy,
                                    tag = "app-lock-biometric-unlock"
                                )
                            }
                            UnlockFormBody(
                                code,
                                "app-lock-code",
                                enabled = !ui.busy && !waiting,
                                onEdited = vm::edited,
                                statusKey = when {
                                    waiting -> StatusEvent.Wait(ui.waitStarts)
                                    ui.notice != null -> StatusEvent.Refusal(ui.refusals)
                                    else -> null
                                },
                                status = {
                                    // One status line, replaced on every state change: the countdown while a wait applies, else
                                    // the notice. Both are the lock family's error status line; the wait is announced once when
                                    // it starts, never on each tick.
                                    if (waiting) {
                                        val wait = stringResource(
                                            R.string.app_lock_countdown,
                                            (ui.waitSecs / 60).toString().padStart(2, '0'),
                                            (ui.waitSecs % 60).toString().padStart(2, '0')
                                        )
                                        StatusLine(
                                            stringResource(
                                                if (ui.phraseAccepted) R.string.app_lock_phrase_accepted else R.string.app_lock_wait,
                                                wait
                                            ),
                                            tag = "app-lock-wait",
                                            announce = ui.waitStarts
                                        )
                                    } else {
                                        ui.notice?.let { StatusLine(it.render(), tag = "app-lock-notice", announce = ui.refusals) }
                                    }
                                },
                                unlockTag = "app-lock-unlock",
                                onUnlock = { vm.unlock(code) },
                                unlockKind = if (showBiometric) KitButtonKind.Secondary else KitButtonKind.Primary
                            )
                            // Early recovery (before the attempts are used up) opens the same recovery as the exhausted
                            // page; its first step says recovery needs the current account code.
                            RecoverEarly(enabled = !ui.busy) { vm.startRecovery() }
                            if (asPage) {
                                AddAnotherAccount(onAddAccount)
                            } else if (onExitCover != null && !ui.removeOpen) {
                                CoverExitButton(
                                    resolvedAccountCount,
                                    enabled = !ui.busy && !ui.removing,
                                    onExit = onExitCover
                                )
                            }
                        }
                    }
                }
            }
        }
    }
    removedText?.let { text ->
        Box(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing).padding(theme.gap.dp), Alignment.BottomCenter) {
            Surface(
                color = MaterialTheme.colorScheme.inverseSurface,
                contentColor = MaterialTheme.colorScheme.inverseOnSurface,
                shape = RoundedCornerShape(theme.gap.dp),
                // Announced once by TalkBack, without taking focus.
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }.testTag("account-removed-notice")
            ) {
                Text(text, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(theme.gap.dp))
            }
        }
    }
}

/**
 * The lock form's secondary way into the recovery of the locked account, under Unlock on the cover, the only account's page
 * and a row's page: the same recovery the exhausted page opens.
 */
@Composable
internal fun RecoverEarly(enabled: Boolean, onRecover: () -> Unit) {
    KitButton(
        stringResource(R.string.app_lock_restore),
        onRecover,
        Modifier.fillMaxWidth(),
        kind = KitButtonKind.Text,
        enabled = enabled,
        tag = "app-lock-recover-early"
    )
}

/** The lock page's quiet way to the create, link and restore paths (no dead end). */
@Composable
private fun AddAnotherAccount(onAddAccount: () -> Unit) {
    KitButton(
        stringResource(R.string.ui_add_another_account),
        onAddAccount,
        Modifier.fillMaxWidth(),
        kind = KitButtonKind.Text,
        tag = "app-lock-add-account"
    )
}

/**
 * The quiet way out of the app-lock cover, matching iOS `AppLockCoverExitButton`:
 * "Back to accounts" when more than one account exists on this device, else "Add another account".
 */
@Composable
private fun CoverExitButton(accountCount: Int, enabled: Boolean, onExit: () -> Unit) {
    val multiple = accountCount > 1
    KitButton(
        stringResource(if (multiple) R.string.ui_back_to_accounts else R.string.ui_add_another_account),
        onExit,
        Modifier.fillMaxWidth(),
        kind = KitButtonKind.Text,
        enabled = enabled,
        tag = if (multiple) "app-lock-back-to-accounts" else "app-lock-add-account"
    )
}

/**
 * The phrase restore of the locked account, drawn inside the cover: the cover stays up and no shell page opens under it.
 * The account is fixed to the lock's account, so there is no picker and no other onboarding entry. Back returns to the
 * code form; a recovered account goes through the normal unlock path.
 */
@Composable
private fun LockRecovery(
    account: String,
    name: String?,
    notice: UiText?,
    onBack: () -> Unit,
    onRecovered: () -> Unit,
    onRefused: (AccountCodeRefusal?) -> Boolean,
    refusals: Int
) {
    val ceremony = hiltViewModel<OnboardingViewModel>(key = "app-lock-recovery")
    val state by ceremony.state.collectAsStateWithLifecycle()
    val entry = remember { RecoveryEntry() }
    DisposableEffect(Unit) {
        onDispose {
            entry.phrase.clear()
            entry.code.clear()
            // Leaving the cover (suspend or the lock lifting) ends the core recover session, not only the typed buffers.
            ceremony.cancelRecovery()
        }
    }
    LaunchedEffect(account) { ceremony.requestRecovery(account) }
    LaunchedEffect(ceremony) {
        ceremony.events.collect { event ->
            when (event) {
                is OnboardingEvent.AccountSelected -> onRecovered()
                // Back to the first step: `begin` again re-reads the fingerprint (mismatch already auto-restarts inside VM).
                is OnboardingEvent.RecoveryRefused -> if (
                    onRefused(event.refusal) && event.refusal != AccountCodeRefusal.RECOVERY_PHRASE_MISMATCH
                ) {
                    ceremony.requestRecovery(account)
                }
                else -> Unit
            }
        }
    }
    val leave = {
        ceremony.onAction(OnboardingAction.Back)
        onBack()
    }
    BackHandler(onBack = leave)
    LockRecoveryScreen(account, name, notice ?: state.notice?.message, state, entry, ceremony::onAction, leave, refusals)
}

/**
 * What the cover's recovery draws: its title, the account row, the neutral instruction and caution with the phrase and code
 * fields, a refusal as one status line directly above Recover ([notice], announced on every refusal event counted by
 * [refusals]), then Recover and Back.
 */
@Composable
fun LockRecoveryScreen(
    account: String,
    name: String?,
    notice: UiText?,
    state: OnboardingState,
    entry: RecoveryEntry,
    onAction: (OnboardingAction) -> Unit,
    onBack: () -> Unit,
    refusals: Int = 0
) {
    val theme = LocalRFTheme.current
    CoverSurface {
        Column(verticalArrangement = Arrangement.spacedBy(theme.gap.dp), modifier = Modifier.testTag("app-lock-recovery")) {
            // A page about one known account is titled "Recover this account".
            Text(
                stringResource(R.string.app_lock_recover_title),
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                modifier = Modifier.semantics { heading() }.testTag("app-lock-recovery-title")
            )
            // Every recovery step names the account it recovers, with its short id line and its state.
            AccountIdentity(
                name,
                status = stringResource(R.string.ui_locked),
                accountId = account,
                nameTag = "app-lock-recovery-name"
            )
            if (state.busy) Text(stringResource(R.string.ui_please_wait), style = MaterialTheme.typography.bodyMedium)
            if (state.recovery != null) RecoverPage(state, entry, onAction, showAccount = false)
            RefusalGroup(notice?.let { StatusEvent.Refusal(refusals) }) {
                notice?.let { StatusLine(it.render(), tag = "app-lock-notice", announce = refusals) }
                if (state.recovery != null) {
                    KitButton(
                        stringResource(R.string.ui_recover_account_action),
                        { onAction(OnboardingAction.ConfirmRecover(entry.phrase, entry.code)) },
                        Modifier.fillMaxWidth(),
                        enabled = !state.busy && entry.ready(),
                        tag = "confirm-recovery"
                    )
                }
            }
            KitButton(
                stringResource(R.string.ui_back),
                onBack,
                Modifier.fillMaxWidth(),
                kind = KitButtonKind.Secondary,
                tag = "app-lock-recovery-back"
            )
        }
    }
}

/**
 * A refusal or failure as one status line (the lock family's error line, as on iOS and desktop): an inline leading alert icon
 * and body text in the error colour, no heading, no container and no dismiss action. The text is the line's one
 * accessibility node and carries the [tag]. Each new [announce] (a refusal event, or the start of a wait) draws the text as a
 * new polite live region, which screen readers announce when it appears: a refusal that repeats the previous text is
 * announced again. The live region holds only the first text of an event, so a ticking countdown is announced when the wait
 * starts and not on each tick. The icon is decoration.
 */
@Composable
internal fun StatusLine(text: String, tag: String? = null, announce: Any? = Unit) {
    val theme = LocalRFTheme.current
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy((theme.gap * .5f).dp)) {
        // The icon sits on the first line of the text at any font scale; the text alone carries the meaning.
        val style = MaterialTheme.typography.bodyMedium
        val line = style.lineHeight.takeIf { it.isSp } ?: (style.fontSize * STATUS_LINE)
        Box(Modifier.heightIn(min = with(LocalDensity.current) { line.toDp() })) {
            // The icon keeps its share of the text size (18 dp at the 14 sp body), so it stays balanced at large text.
            val icon = with(LocalDensity.current) { style.fontSize.toDp().value } * STATUS_ICON_SHARE
            KitIcon("circle-alert", maxOf(STATUS_ICON, icon), theme.danger, Modifier.align(Alignment.Center))
        }
        key(announce) {
            val first = remember { text }
            Text(
                text,
                style = MaterialTheme.typography.bodyMedium,
                color = theme.danger,
                modifier = Modifier.weight(1f)
                    .semantics { if (text == first) liveRegion = LiveRegionMode.Polite }
                    .then(if (tag != null) Modifier.testTag(tag) else Modifier)
            )
        }
    }
}

private const val STATUS_ICON = 18f

/** The status icon's size as a share of the body text size. */
private const val STATUS_ICON_SHARE = 18f / 14f

/** The body line height as a share of its font size, when the style leaves it unspecified. */
private const val STATUS_LINE = 1.4f

/**
 * The unlock form shared by the cover, the only account's lock page and a row's lock page (one unlock layout for one state):
 * the instruction, the code field, one status line and Unlock. The account row above it and any quiet link below it are
 * the caller's. Each new [statusKey] (a refusal, a wait) brings the status line and Unlock under it into view, so at the
 * largest text in landscape the line is never left below the fold.
 */
@Composable
internal fun UnlockFormBody(
    code: ErasableBuffer,
    codeTag: String,
    enabled: Boolean,
    onEdited: () -> Unit,
    status: @Composable () -> Unit,
    unlockTag: String,
    onUnlock: () -> Unit,
    statusKey: Any? = null,
    unlockKind: KitButtonKind = KitButtonKind.Primary
) {
    Text(stringResource(R.string.app_lock_body), style = MaterialTheme.typography.bodyLarge)
    AccountCodeField(
        code,
        stringResource(R.string.ui_account_code),
        codeTag,
        enabled = enabled,
        helper = stringResource(R.string.ui_account_code_explanation),
        onEdited = onEdited
    )
    RefusalGroup(statusKey) {
        status()
        KitButton(
            stringResource(R.string.ui_unlock),
            onUnlock,
            Modifier.fillMaxWidth(),
            kind = unlockKind,
            enabled = enabled,
            tag = unlockTag
        )
    }
}

/**
 * A status line and the action it refers to. Each new [key] (a refusal, the start of a wait) brings both into view, so at
 * the largest text in landscape the line is never left below the fold of a scrolling page.
 */
@Composable
internal fun RefusalGroup(key: Any?, content: @Composable () -> Unit) {
    val theme = LocalRFTheme.current
    val shown = remember { BringIntoViewRequester() }
    Column(Modifier.bringIntoViewRequester(shown), verticalArrangement = Arrangement.spacedBy(theme.gap.dp)) { content() }
    LaunchedEffect(key) { if (key != null) shown.bringIntoView() }
}

/** What brought a status line on: the start of a wait, or a refusal; each new one is announced and brought into view. */
internal sealed interface StatusEvent {
    data class Wait(val count: Int) : StatusEvent
    data class Refusal(val count: Int) : StatusEvent
}

/**
 * The wrong-code line. When core reports how many code attempts are left ([attemptsLeft]), the same line carries the count
 * ("That account code is not right. 3 attempts left."); without it, the plain sentence.
 */
internal fun wrongCodeText(attemptsLeft: Long? = null): UiText =
    attemptsLeft?.takeIf { it > 0L }?.let { UiText.Quantity(R.plurals.app_lock_code_wrong_attempts, it.toULong()) }
        ?: uiText(R.string.app_lock_code_wrong)

/**
 * The lock family's frame: the form column capped at the kit's form width (480 dp), centred, and scrolling, so in landscape,
 * at the largest font scale or above the keyboard every control can be reached and the code slots keep their size.
 */
@Composable
internal fun LockFrame(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Column(
        modifier.fillMaxSize().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        // The frame sits on the theme's page tone with no Material surface: text takes the theme's text colour (dark theme).
        CompositionLocalProvider(LocalContentColor provides LocalRFTheme.current.text) {
            Box(Modifier.kitFormColumn()) { content() }
        }
    }
}

/**
 * An opaque cover: the content under it receives no pointer input while it is up. The blocker is a sibling drawn behind
 * the cover's own content, not a modifier on their common parent: a touch on a control reaches only that control, and a
 * touch anywhere else ends at the blocker, so the shell underneath is never hit. A parent that consumed every event would
 * also consume the simulated move Compose sends when the layout changes under a held pointer (the countdown line going
 * away, the keyboard insets), and a pressed button that sees a consumed move cancels its click. The form column is capped
 * at the kit's form width (480 dp) and centred, and scrolls, so in landscape or on a tall screen the code slots keep their size.
 */
@Composable
private fun CoverSurface(content: @Composable () -> Unit) {
    val theme = LocalRFTheme.current
    val focus = LocalFocusManager.current
    val coverFocus = LocalAppLockCoverFocus.current ?: remember { AppLockCoverFocus() }
    // Focus starts on the cover's anchor, a non-text target, so the keyboard is not raised when the app returns from the
    // background; the code field takes focus only when the user taps it or tabs to it. Focus cannot leave the cover.
    LaunchedEffect(coverFocus) {
        focus.clearFocus(force = true)
        coverFocus.take()
    }
    CompositionLocalProvider(LocalInAppLockCover provides true) {
        Box(Modifier.fillMaxSize().background(theme.bg).focusTrap()) {
            Spacer(Modifier.matchParentSize().consumeAllPointers())
            Box(
                Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing).padding(theme.gap.dp)
                    .let { with(coverFocus) { it.coverAnchor() } }
            ) {
                LockFrame { content() }
            }
        }
    }
}

/** Takes the pointer events no cover control handles, so nothing under the cover is pressed or scrolled. */
private fun Modifier.consumeAllPointers(): Modifier = pointerInput(Unit) {
    awaitPointerEventScope {
        while (true) {
            awaitPointerEvent().changes.forEach { it.consume() }
        }
    }
}
