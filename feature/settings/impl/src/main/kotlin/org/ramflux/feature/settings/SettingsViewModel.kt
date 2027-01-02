// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.settings
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.collections.immutable.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import org.ramflux.data.*
import org.ramflux.designsystem.*
import org.ramflux.designsystem.kit.InvitationQr
import org.ramflux.feature.settings.impl.R

@HiltViewModel
class SettingsViewModel @Inject constructor(
    private val accounts: AccountAccessRepository,
    private val devices: DeviceDirectoryRepository,
    private val accountStatus: AccountStatusRepository,
    private val preferences: AppearanceRepository,
    private val session: ClientSessionRepository,
    private val language: LanguageRepository,
    private val security: AccountSecurityRepository,
    private val avatars: AvatarRepository,
    private val pairingStore: PairingOperationStore = MemoryPairingOperationStore(),
    private val biometrics: BiometricUnlockStore = UnavailableBiometricUnlockStore
) : ViewModel() {
    constructor(
        accounts: AccountAccessRepository,
        devices: DeviceDirectoryRepository,
        accountStatus: AccountStatusRepository,
        preferences: AppearanceRepository,
        session: ClientSessionRepository,
        language: LanguageRepository,
        security: AccountSecurityRepository
    ) : this(
        accounts,
        devices,
        accountStatus,
        preferences,
        session,
        language,
        security,
        NoOpAvatarRepository,
        MemoryPairingOperationStore(),
        UnavailableBiometricUnlockStore
    )
    private val local = MutableStateFlow(SettingsState())
    private val channel = Channel<SettingsEvent>(Channel.BUFFERED)
    val events = channel.receiveAsFlow()
    private val saving = MutableStateFlow(false)
    val state = combine(
        local,
        preferences.appearance,
        session.status,
        saving,
        language.language
    ) { screen, appearance, status, savingTheme, locale ->
        val visible = if (status.phase == ClientPhase.OPEN) {
            screen
        } else {
            screen.copy(
                accountLabel = null,
                accountShortId = null,
                devices = persistentListOf(),
                devicesLoaded = false,
                status = null,
                accountRequired = false,
                loading = false,
                problem = uiText(R.string.settings_closed)
            )
        }
        visible.copy(
            selectedTheme = appearance.themeId ?: when (appearance.value) {
                Appearance.SYSTEM -> null
                Appearance.LIGHT -> "light"
                Appearance.DARK -> "dark"
            },
            savingTheme = appearance.loading || savingTheme,
            languages = language.languages.toPersistentList(),
            selectedLanguage = screen.languageDraft ?: locale.value,
            savedLanguage = locale.value,
            savingLanguage = locale.loading || screen.savingLanguage,
            problem = locale.problem?.message() ?: appearance.problem?.message()
                ?: if (appearance.themeId != null && ThemeCatalog.find(appearance.themeId) == null) {
                    uiText(R.string.settings_theme_missing)
                } else {
                    visible.problem
                }
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000, replayExpirationMillis = 0), SettingsState())
    private var request: Job? = null
    private var preferenceJob: Job? = null
    private var capability: Job? = null
    private var languageJob: Job? = null
    private var avatarJob: Job? = null
    private var avatarRevision: AvatarRevision? = null
    private var avatarGeneration = 0L
    private var usernameStatusJob: Job? = null
    private var deleteAccountJob: Job? = null
    private var diagnosticsExportJob: Job? = null
    private var pendingDiagnosticsExport: ByteArray? = null
    private val deleteCodeDigits = CharArray(AccountCode.DIGITS)
    private var deleteCodeLength = 0
    private var ticket = 0L
    private var reads = 0L
    private var activeAccount: String? = null
    private val lifecycle = viewModelScope.launch {
        session.status.map { it.phase to it.generation }.distinctUntilChanged().collect { (phase, _) ->
            request?.cancel()
            capability?.cancel()
            avatarJob?.cancel()
            usernameStatusJob?.cancel()
            diagnosticsExportJob?.cancel()
            pendingDiagnosticsExport = null
            avatarRevision = null
            avatarGeneration++
            activeAccount = null
            endPairing()
            ticket++
            local.update {
                it.copy(
                    accountId = null, accountLabel = null, accountShortId = null, avatar = SettingsAvatar(),
                    username = null, usernameState = null, usernameName = null, usernameReason = null,
                    devices = persistentListOf(), devicesLoaded = false, status = null,
                    diagnosticsExport = SettingsDiagnosticsExport(),
                    deviceProblem = null, statusProblem = null, accountRequired = false, loading = false, problem = null,
                    unavailable = null, confirmRevoke = null, networkingRecovery = false, confirmNetworkingRecovery = false,
                    appLock = SettingsAppLock(biometricAvailability = biometrics.availability()),
                    accountDelete = SettingsAccountDelete()
                )
            }
            if (phase == ClientPhase.OPEN && session.status.value.isLive()) onAction(SettingsAction.Refresh)
        }
    }
    private val suspendWatch = viewModelScope.launch {
        var wasPausedWhileOpen = false
        session.status.map { it.phase to it.isLive() }.distinctUntilChanged().collect { (phase, live) ->
            if (!live) {
                if (phase == ClientPhase.OPEN) {
                    request?.cancel()
                    local.update { it.copy(loading = false) }
                    wasPausedWhileOpen = true
                } else {
                    wasPausedWhileOpen = false
                }
            } else if (wasPausedWhileOpen) {
                wasPausedWhileOpen = false
                onAction(SettingsAction.Refresh)
            }
        }
    }
    private val accountWatch = viewModelScope.launch {
        val initialRevision = (accounts.revisions as? SharedFlow<Int>)?.replayCache?.lastOrNull()
        var skippedInitial = false
        accounts.revisions.collect { revision ->
            if (!skippedInitial && initialRevision != null && revision == initialRevision) {
                skippedInitial = true
                return@collect
            }
            skippedInitial = true
            if (!session.status.value.isLive()) return@collect
            request?.cancel()
            read()
            if (local.value.page == SettingsPage.APP_LOCK || local.value.page == SettingsPage.PRIVACY) readAppLock()
            if (local.value.page == SettingsPage.USERNAME) readUsername()
        }
    }
    fun onAction(action: SettingsAction) {
        when (action) {
            is SettingsAction.Language -> if (languageJob?.isActive != true) local.update { it.copy(languageDraft = action.language) }
            SettingsAction.ApplyLanguage -> if (languageJob?.isActive != true) {
                val choice = local.value.languageDraft ?: language.language.value.value
                languageJob = viewModelScope.launch {
                    local.update { it.copy(savingLanguage = true, problem = null) }
                    try {
                        when (val result = language.setLanguage(choice)) {
                            is ClientResult.Ready -> local.update { it.copy(languageDraft = null) }
                            is ClientResult.Failed -> local.update { it.copy(problem = result.problem.message()) }
                            is ClientResult.Unavailable -> local.update { it.copy(unavailable = result.reason.message()) }
                        }
                    } finally {
                        local.update { it.copy(savingLanguage = false) }
                    }
                }
            }
            SettingsAction.Refresh -> if (session.status.value.isLive() && request?.isActive != true) {
                read()
                if (local.value.page == SettingsPage.APP_LOCK || local.value.page == SettingsPage.PRIVACY) readAppLock()
                if (local.value.page == SettingsPage.USERNAME) readUsername()
            }
            SettingsAction.Back -> {
                request?.cancel()
                capability?.cancel()
                ticket++
                val page = local.value.page
                if (page == SettingsPage.GENERAL) {
                    endPairing()
                    leave(SettingsEvent.Back)
                } else {
                    if (page == SettingsPage.PAIRING) endPairing()
                    if (page == SettingsPage.ACCOUNT) closeCodeChange()
                    if (page == SettingsPage.DELETE_ACCOUNT) resetDeleteAuth()
                    if (page == SettingsPage.DIAGNOSTICS) cancelDiagnosticsExport()
                    if (page == SettingsPage.USERNAME && usernameJob?.isActive != true) {
                        local.update {
                            it.copy(
                                usernameClaim = SettingsUsernameClaim()
                            )
                        }
                    }
                    local.update {
                        it.copy(
                            page = parent(page),
                            loading = false,
                            problem = null,
                            unavailable = null,
                            confirmRevoke = null,
                            confirmNetworkingRecovery = false,
                            avatar = it.avatar.copy(confirmRemove = false)
                        )
                    }
                }
            }
            SettingsAction.OpenAccount -> leave(SettingsEvent.OpenAccount)
            SettingsAction.Permissions -> push(SettingsEvent.Permissions)
            SettingsAction.Delivery -> push(SettingsEvent.Delivery)
            SettingsAction.MyCard -> push(SettingsEvent.MyCard)
            SettingsAction.Connections -> push(SettingsEvent.Connections)
            SettingsAction.Backup -> push(SettingsEvent.Backup)
            SettingsAction.Storage -> activeAccount?.let { push(SettingsEvent.Storage(it)) }
            SettingsAction.PickAvatar -> if (activeAccount != null && !local.value.avatar.working) {
                push(SettingsEvent.PickAvatar)
            }
            is SettingsAction.UploadAvatar -> uploadAvatar(action.rawImageBytes)
            SettingsAction.AvatarReadFailed -> local.update {
                it.copy(avatar = it.avatar.copy(working = false, problem = uiText(R.string.settings_avatar_invalid)))
            }
            SettingsAction.RequestRemoveAvatar -> if (local.value.avatar.hasAvatar && !local.value.avatar.working) {
                local.update { it.copy(avatar = it.avatar.copy(confirmRemove = true, problem = null)) }
            }
            SettingsAction.CancelRemoveAvatar -> local.update {
                it.copy(avatar = it.avatar.copy(confirmRemove = false))
            }
            SettingsAction.ConfirmRemoveAvatar -> removeAvatar()
            SettingsAction.OpenUsernameClaim -> if (usernameJob?.isActive != true && activeAccount != null) {
                local.update { it.copy(usernameClaim = SettingsUsernameClaim(step = SettingsUsernameStep.NAME)) }
            }
            is SettingsAction.UsernameName -> local.update {
                it.copy(usernameClaim = it.usernameClaim.copy(name = action.text.take(MAX_USERNAME_NAME), problem = null))
            }
            SettingsAction.UsernameNext -> local.update {
                val form = it.usernameClaim
                val name = form.name.trim().let { typed -> if (typed.startsWith(USERNAME_SIGIL)) typed.drop(1) else typed }
                if (form.working || form.step != SettingsUsernameStep.NAME) {
                    it
                } else if (name.isEmpty()) {
                    it.copy(usernameClaim = form.copy(problem = uiText(R.string.settings_username_empty)))
                } else {
                    it.copy(usernameClaim = form.copy(name = name, step = SettingsUsernameStep.PHRASE, problem = null))
                }
            }
            SettingsAction.CancelUsername -> if (usernameJob?.isActive != true) {
                local.update { it.copy(usernameClaim = SettingsUsernameClaim()) }
            }
            is SettingsAction.ClaimUsername -> submitUsername(action.phrase)
            is SettingsAction.Page -> {
                if (action.page == SettingsPage.PAIRING && !canLinkFromThisDevice()) return
                capability?.cancel()
                local.update {
                    it.copy(
                        page = action.page,
                        problem = null,
                        unavailable = null,
                        confirmRevoke = null,
                        confirmNetworkingRecovery = false,
                        avatar = it.avatar.copy(confirmRemove = false)
                    )
                }
                if (action.page == SettingsPage.PRIVACY) {
                    readPolicy()
                    readAppLock()
                }
                if (action.page == SettingsPage.APP_LOCK) readAppLock()
                if (action.page == SettingsPage.USERNAME) readUsername()
                if (action.page == SettingsPage.PAIRING) resumePersistedPairingIfAny()
                if (action.page == SettingsPage.DIAGNOSTICS && !local.value.diagnosticsExport.working) {
                    local.update { it.copy(diagnosticsExport = SettingsDiagnosticsExport()) }
                }
            }
            is SettingsAction.Theme -> if (preferenceJob?.isActive != true && (action.id == null || ThemeCatalog.find(action.id) != null)) {
                capability?.cancel()
                preferenceJob = viewModelScope.launch {
                    saving.value = true
                    local.update { it.copy(problem = null, unavailable = null) }
                    try {
                        val result = if (action.id == null) {
                            preferences.setAppearance(Appearance.SYSTEM)
                        } else {
                            preferences.setNamedTheme(action.id)
                        }
                        when (result) {
                            is ClientResult.Ready -> Unit
                            is ClientResult.Failed -> local.update { it.copy(problem = result.problem.message()) }
                            is ClientResult.Unavailable -> local.update { it.copy(unavailable = result.reason.message()) }
                        }
                    } finally {
                        saving.value = false
                        local.update { it.copy(savingTheme = false) }
                    }
                }
            }
            is SettingsAction.Revoke -> {
                val currentDevices = local.value.devices
                val localIsPrimary = currentDevices.any { it.local && it.isPrimary }
                if (localIsPrimary && currentDevices.any { it.id == action.id && !it.local && !it.isPrimary }) {
                    local.update { it.copy(confirmRevoke = action.id) }
                }
            }
            SettingsAction.CancelRevoke -> local.update { it.copy(confirmRevoke = null) }
            SettingsAction.ConfirmRevoke -> {
                val device = local.value.confirmRevoke ?: return
                local.update { it.copy(confirmRevoke = null) }
                val currentDevices = local.value.devices
                val localIsPrimary = currentDevices.any { it.local && it.isPrimary }
                if (!localIsPrimary || currentDevices.none { it.id == device && !it.local && !it.isPrimary }) return
                val account = activeAccount ?: return
                capability {
                    devices.revoke(account, device).also { if (it is ClientResult.Ready) read() }
                }
            }
            SettingsAction.Lock -> lockNow()
            is SettingsAction.AccountExit -> activeAccount?.let { account ->
                // The confirmation acts on the account and name shown when it opened, whatever a later read rebinds.
                local.update {
                    it.copy(
                        confirmExit = action.exit,
                        exitAccountId = account,
                        exitAccountName = it.accountLabel,
                        exitUnderstood = false
                    )
                }
            }
            SettingsAction.CancelAccountExit -> closeExit()
            is SettingsAction.ExitUnderstood -> if (local.value.confirmExit == SettingsAccountExit.REMOVE) {
                local.update { it.copy(exitUnderstood = action.checked) }
            }
            SettingsAction.ConfirmAccountExit -> {
                val exit = local.value.confirmExit ?: return
                val target = local.value.exitAccountId
                val name = local.value.exitAccountName
                val understood = local.value.exitUnderstood
                closeExit()
                // Removal needs the box; the target must still be the open account, otherwise nothing leaves the phone.
                if (target == null || target != activeAccount) return
                if (exit == SettingsAccountExit.REMOVE && !understood) return
                capability {
                    when (exit) {
                        SettingsAccountExit.SIGN_OUT -> accounts.signOut(target)
                        SettingsAccountExit.REMOVE -> accounts.removeLocal(target)
                        SettingsAccountExit.UNLINK_SELF -> accounts.unlinkSelf(target)
                    }.also {
                        if (it is ClientResult.Ready) {
                            // The notice is drawn by the app window, so it survives this page leaving for the picker
                            // or onboarding (the last account) and names the account the confirmation showed.
                            if (exit == SettingsAccountExit.REMOVE) accounts.announceRemoved(name)
                            if (exit == SettingsAccountExit.UNLINK_SELF) session.recheckAppLock()
                            leave(SettingsEvent.OpenAccount)
                        }
                    }
                }
            }
            SettingsAction.StartPairing -> startPairing()
            is SettingsAction.ScanPairingQr -> scanPairingQr(action.payload)
            SettingsAction.InvalidPairingQr ->
                if (canLinkFromThisDevice() && local.value.pairing.step == PairingStep.IDLE && pairingJob?.isActive != true) {
                    pairing { it.copy(problem = uiText(R.string.settings_pairing_scan_invalid_qr), result = null) }
                }
            SettingsAction.RestartPairingScan ->
                if (canLinkFromThisDevice() && local.value.pairing.step == PairingStep.ENDED && pairingJob?.isActive != true) {
                    pairing { SettingsPairing(step = PairingStep.IDLE, scanAttempt = it.scanAttempt + 1) }
                }
            is SettingsAction.InvitationAsText -> pairing { it.copy(invitationAsText = action.text) }
            is SettingsAction.ComparePairing -> pairingStep(
                PairingStep.COMPARE
            ) { account, state -> security.confirmPairing(account, state, action.match) }
            SettingsAction.ApprovePairing -> if (local.value.pairing.step == PairingStep.REVIEW && pairingJob?.isActive != true) {
                pairing { it.copy(confirmApprove = true, problem = null) }
            }
            SettingsAction.ConfirmApprovePairing -> if (local.value.pairing.confirmApprove) {
                pairingStep(PairingStep.REVIEW) { account, state -> security.approvePairing(account, state, true) }
            }
            SettingsAction.DeclinePairing -> pairingStep(
                PairingStep.REVIEW
            ) { account, state -> security.approvePairing(account, state, false) }
            SettingsAction.CancelPairing -> cancelPairing()
            is SettingsAction.RequestPolicy -> writePolicy(action.policy)
            is SettingsAction.AccountReach -> writeReach(action.open)
            is SettingsAction.CallAlwaysRelay -> writeCallAlwaysRelay(action.enabled)
            is SettingsAction.SetAppLock -> writeAppLock(action.enabled, local.value.appLock.timeoutMs)
            is SettingsAction.AppLockTimeout -> writeAppLock(local.value.appLock.enabled, action.timeoutMs)
            SettingsAction.OpenCodeChange -> if (activeAccount != null) {
                closeCodeChange()
                local.update { it.copy(codeChange = SettingsCodeChange(open = true)) }
            }
            is SettingsAction.CodeDigit -> codeDigit(action.next, action.digit)
            is SettingsAction.RepeatDigit -> repeatDigit(action.digit)
            SettingsAction.SubmitCodeChange -> submitCodeChange()
            SettingsAction.CloseCodeChange -> closeCodeChange()
            is SettingsAction.ReauthDigit -> reauthDigit(action.digit)
            SettingsAction.SubmitReauth -> submitReauth()
            SettingsAction.CancelReauth -> AttendedAccountCode.refuse()
            SettingsAction.RecoverAccount -> activeAccount?.let { push(SettingsEvent.Recover(it)) }
            SettingsAction.RecoverNetworking -> if (activeAccount != null && local.value.networkingRecovery) {
                local.update { it.copy(confirmNetworkingRecovery = true) }
            }
            SettingsAction.DismissRecoverNetworking -> local.update { it.copy(confirmNetworkingRecovery = false) }
            SettingsAction.ConfirmRecoverNetworking -> {
                val account = activeAccount
                val asked = local.value.confirmNetworkingRecovery
                local.update { it.copy(confirmNetworkingRecovery = false) }
                if (account == null || !asked || !local.value.networkingRecovery) return
                // account.status is read again: the ceremony starts only for an account that still needs it.
                capability {
                    when (val needed = accounts.networkingRecoveryNeeded(account)) {
                        is ClientResult.Ready -> {
                            if (needed.value && activeAccount == account) {
                                push(SettingsEvent.Recover(account))
                            } else {
                                local.update { it.copy(networkingRecovery = false) }
                            }
                            ClientResult.Ready(Unit)
                        }
                        is ClientResult.Failed -> needed
                        is ClientResult.Unavailable -> needed
                    }
                }
            }
            SettingsAction.OpenDeleteAccount -> openDeleteAccountPage()
            is SettingsAction.DeleteAccountWithBiometrics -> deleteAccountWithBiometrics(action.activity, action.copy)
            SettingsAction.DeleteAccountUseCode -> if (deleteAccountJob?.isActive != true) {
                wipeDeleteCode()
                local.update {
                    it.copy(
                        accountDelete = it.accountDelete.copy(
                            step = SettingsDeleteAuthStep.CODE_KEYPAD,
                            codeDigits = 0,
                            problem = null
                        )
                    )
                }
            }
            SettingsAction.DeleteAccountUsePhrase -> if (deleteAccountJob?.isActive != true) {
                wipeDeleteCode()
                local.update {
                    it.copy(
                        accountDelete = it.accountDelete.copy(
                            step = SettingsDeleteAuthStep.RECOVERY_PHRASE,
                            codeDigits = 0,
                            problem = null
                        )
                    )
                }
            }
            is SettingsAction.DeleteCodeDigit -> deleteCodeDigit(action.digit)
            SettingsAction.SubmitDeleteWithCode -> submitDeleteWithCode()
            is SettingsAction.SubmitDeleteWithPhrase -> submitDeleteWithPhrase(action.phrase)
            SettingsAction.CancelDeleteAuth -> resetDeleteAuth()
            SettingsAction.ExportDiagnostics -> exportDiagnostics()
            SettingsAction.DiagnosticsExportSaved -> {
                pendingDiagnosticsExport = null
                local.update { it.copy(diagnosticsExport = SettingsDiagnosticsExport(saved = true)) }
            }
            SettingsAction.DiagnosticsExportCancelled -> {
                pendingDiagnosticsExport = null
                local.update { it.copy(diagnosticsExport = it.diagnosticsExport.copy(working = false)) }
            }
            SettingsAction.DiagnosticsExportFailed -> {
                pendingDiagnosticsExport = null
                local.update {
                    it.copy(
                        diagnosticsExport = SettingsDiagnosticsExport(
                            problem = uiText(R.string.settings_diagnostics_export_failed)
                        )
                    )
                }
            }
        }
    }

    /** Hands over and clears the prepared sanitized diagnostics payload once the SAF destination is chosen. */
    fun takePendingDiagnosticsExport(): ByteArray? = pendingDiagnosticsExport.also { pendingDiagnosticsExport = null }

    private fun exportDiagnostics() {
        if (diagnosticsExportJob?.isActive == true || local.value.diagnosticsExport.working) return
        if (session.status.value.phase != ClientPhase.OPEN) {
            local.update {
                it.copy(diagnosticsExport = SettingsDiagnosticsExport(problem = uiText(R.string.settings_closed)))
            }
            return
        }
        val expected = ticket
        val generation = session.status.value.generation
        val account = activeAccount
        pendingDiagnosticsExport = null
        local.update { it.copy(diagnosticsExport = SettingsDiagnosticsExport(working = true)) }
        diagnosticsExportJob = viewModelScope.launch {
            val result = accountStatus.exportSanitizedDiagnostics(account)
            if (ticket != expected ||
                generation != session.status.value.generation ||
                session.status.value.phase != ClientPhase.OPEN
            ) {
                pendingDiagnosticsExport = null
                local.update { it.copy(diagnosticsExport = SettingsDiagnosticsExport()) }
                return@launch
            }
            when (result) {
                is ClientResult.Ready -> {
                    pendingDiagnosticsExport = result.value
                    push(SettingsEvent.SaveDiagnosticsExport(diagnosticsExportFileName(System.currentTimeMillis())))
                }
                is ClientResult.Failed -> local.update {
                    it.copy(diagnosticsExport = SettingsDiagnosticsExport(problem = result.problem.message()))
                }
                is ClientResult.Unavailable -> local.update {
                    it.copy(diagnosticsExport = SettingsDiagnosticsExport(problem = result.reason.message()))
                }
            }
        }
    }

    private fun cancelDiagnosticsExport() {
        diagnosticsExportJob?.cancel()
        pendingDiagnosticsExport = null
        local.update { it.copy(diagnosticsExport = SettingsDiagnosticsExport()) }
    }

    private fun parent(page: SettingsPage) = when (page) {
        SettingsPage.DELETE_ACCOUNT -> SettingsPage.ACCOUNT
        SettingsPage.PRIVACY -> SettingsPage.ACCOUNT
        SettingsPage.APP_LOCK -> SettingsPage.PRIVACY
        SettingsPage.USERNAME -> SettingsPage.PRIVACY
        SettingsPage.PAIRING -> SettingsPage.DEVICES
        SettingsPage.LANGUAGE -> SettingsPage.APPEARANCE
        else -> SettingsPage.GENERAL
    }

    // Linking a new device. The invitation token lives only in [invitation], erased when the ceremony leaves INVITED.
    private var invitation: CharArray? = null
    private var invitationQr: InvitationQr? = null
    private var pairingState: PairingState? = null
    private var pairingJob: Job? = null
    private var pairingAccount: String? = null

    /** The begun operation (id, generation), known before the first status read. */
    private var pairingOperation: Pair<String, ULong>? = null

    /** Lends invitation chunk [index] to [block] while a frame is drawn; nothing is copied. */
    fun drawInvitation(index: Int, block: (CharArray) -> Unit) {
        val token = invitation ?: return
        val start = index * INVITATION_CHUNK
        if (index < 0 || start >= token.size) return
        val chunk = token.copyOfRange(start, minOf(token.size, start + INVITATION_CHUNK))
        try {
            block(chunk)
        } finally {
            chunk.fill('\u0000')
        }
    }

    /** Lends the invitation's QR modules to [block] while a frame is drawn; nothing is copied. */
    fun drawInvitationQr(block: ((Int, Int) -> Boolean) -> Unit) {
        invitationQr?.lend(block)
    }

    private fun pairing(update: (SettingsPairing) -> SettingsPairing) = local.update { it.copy(pairing = update(it.pairing)) }

    private fun failedPairing(problem: ClientProblem) = SettingsPairing(
        step = PairingStep.ENDED,
        ended = PairingEnd.FAILED,
        result = problem.statusName,
        problem = problem.pairingMessage()
    )

    private fun eraseInvitation() {
        invitation?.fill('\u0000')
        invitation = null
        invitationQr?.close()
        invitationQr = null
        pairing { it.copy(invitationChunks = 0, invitationModules = 0, invitationAsText = false) }
    }

    private suspend fun <T> withBusyRetry(call: suspend () -> ClientResult<T>): ClientResult<T> {
        val first = call()
        if (first is ClientResult.Failed && first.problem.statusName == PAIRING_BUSY) {
            val waitMs = (first.problem.retryAfterSecs ?: 1L).coerceIn(1L, MAX_BUSY_WAIT_SECS) * 1_000L
            delay(waitMs)
            return call()
        }
        return first
    }

    private fun canLinkFromThisDevice(current: SettingsState = local.value) = activeAccount != null && current.canLinkNewDevice

    private fun startPairing() {
        val account = activeAccount ?: return
        if (!canLinkFromThisDevice()) return
        if (pairingJob?.isActive == true || local.value.pairing.step !in setOf(PairingStep.IDLE, PairingStep.ENDED)) return
        eraseInvitation()
        pairingState = null
        pairingOperation = null
        pairingAccount = account
        local.update { it.copy(pairing = SettingsPairing(step = PairingStep.STARTING)) }
        pairingJob = viewModelScope.launch {
            var begun = withBusyRetry { security.beginPairing(account, DEVICE_NAME) }
            if (begun is ClientResult.Failed && begun.problem.statusName == PAIRING_BUSY) {
                val saved = pairingStore.load(account)
                if (saved != null) {
                    when (val status = security.pairingStatus(account, saved.operationId, saved.generation)) {
                        is ClientResult.Ready -> if (!status.value.phase.terminal) {
                            pairingAccount = account
                            pairingOperation = saved.operationId to saved.generation
                            if (!apply(status.value)) follow(account, saved.operationId, saved.generation)
                            return@launch
                        } else {
                            pairingStore.clear(account)
                            begun = security.beginPairing(account, DEVICE_NAME)
                        }
                        is ClientResult.Failed -> if (status.problem.statusName in TERMINAL_PAIRING_ERRORS) {
                            pairingStore.clear(account)
                            begun = security.beginPairing(account, DEVICE_NAME)
                        }
                        is ClientResult.Unavailable -> Unit
                    }
                }
            }
            when (val startedResult = begun) {
                is ClientResult.Ready -> startedResult.value.use { started ->
                    val chars = started.token.useOnce { bytes -> Charsets.UTF_8.decode(java.nio.ByteBuffer.wrap(bytes)) }
                    val token = CharArray(chars.remaining()).also { chars.get(it) }
                    if (chars.hasArray()) chars.array().fill('\u0000')
                    invitation = token
                    invitationQr = InvitationQr.encode(token)
                    pairingOperation = started.operationId to started.generation
                    pairingStore.save(account, SavedPairingOperation(started.operationId, started.generation))
                    pairing {
                        it.copy(
                            step = PairingStep.INVITED,
                            expiresAt = started.expiresAt,
                            invitationChunks = (token.size + INVITATION_CHUNK - 1) / INVITATION_CHUNK,
                            invitationModules = invitationQr?.modules ?: 0,
                            canCancel = true
                        )
                    }
                    follow(account, started.operationId, started.generation)
                }
                is ClientResult.Failed -> {
                    clearPairingSession()
                    pairing { failedPairing(startedResult.problem) }
                }
                is ClientResult.Unavailable -> {
                    clearPairingSession()
                    pairing {
                        SettingsPairing(step = PairingStep.ENDED, ended = PairingEnd.FAILED, problem = startedResult.reason.message())
                    }
                }
            }
        }
    }

    /** Starts pairing by delivering a sealed invitation to a scanned desktop rendezvous QR code. */
    private fun scanPairingQr(rawPayload: String) {
        val account = activeAccount ?: return
        if (!canLinkFromThisDevice()) return
        if (pairingJob?.isActive == true || local.value.pairing.step !in setOf(PairingStep.IDLE, PairingStep.ENDED)) return
        val parsed = PairingRendezvousQr.parse(rawPayload)
        if (parsed == null) {
            pairing {
                SettingsPairing(
                    step = PairingStep.IDLE,
                    scanAttempt = it.scanAttempt + 1,
                    problem = uiText(R.string.settings_pairing_scan_invalid_qr)
                )
            }
            return
        }
        eraseInvitation()
        pairingState = null
        pairingOperation = null
        pairingAccount = account
        val attempt = local.value.pairing.scanAttempt
        local.update {
            it.copy(
                pairing = SettingsPairing(
                    step = PairingStep.STARTING,
                    scanAttempt = attempt,
                    fromQrScan = true
                )
            )
        }
        pairingJob = viewModelScope.launch {
            var begun = withBusyRetry {
                security.beginPairing(account, DEVICE_NAME, rendezvousQr = parsed.canonicalPayload)
            }
            if (begun is ClientResult.Failed && begun.problem.statusName == PAIRING_BUSY) {
                val saved = pairingStore.load(account)
                if (saved != null) {
                    when (val status = security.pairingStatus(account, saved.operationId, saved.generation)) {
                        is ClientResult.Ready -> if (!status.value.phase.terminal) {
                            pairingAccount = account
                            pairingOperation = saved.operationId to saved.generation
                            if (!apply(status.value)) follow(account, saved.operationId, saved.generation)
                            return@launch
                        } else {
                            pairingStore.clear(account)
                            begun = security.beginPairing(account, DEVICE_NAME, rendezvousQr = parsed.canonicalPayload)
                        }
                        is ClientResult.Failed -> if (status.problem.statusName in TERMINAL_PAIRING_ERRORS) {
                            pairingStore.clear(account)
                            begun = security.beginPairing(account, DEVICE_NAME, rendezvousQr = parsed.canonicalPayload)
                        }
                        is ClientResult.Unavailable -> Unit
                    }
                }
            }
            when (val startedResult = begun) {
                is ClientResult.Ready -> {
                    val started = startedResult.value
                    // Core delivered the sealed invitation via rendezvous; erase local token bytes immediately before polling.
                    started.close()
                    pairingOperation = started.operationId to started.generation
                    pairingStore.save(account, SavedPairingOperation(started.operationId, started.generation))
                    pairing {
                        it.copy(
                            step = PairingStep.WORKING,
                            expiresAt = started.expiresAt,
                            fromQrScan = true,
                            canCancel = true,
                            problem = null
                        )
                    }
                    follow(account, started.operationId, started.generation)
                }
                is ClientResult.Failed -> {
                    clearPairingSession()
                    pairing {
                        SettingsPairing(
                            step = PairingStep.IDLE,
                            scanAttempt = attempt + 1,
                            fromQrScan = true,
                            result = startedResult.problem.statusName,
                            problem = startedResult.problem.pairingMessage(fromScan = true)
                        )
                    }
                }
                is ClientResult.Unavailable -> {
                    clearPairingSession()
                    pairing {
                        SettingsPairing(
                            step = PairingStep.IDLE,
                            scanAttempt = attempt + 1,
                            fromQrScan = true,
                            problem = startedResult.reason.message()
                        )
                    }
                }
            }
        }
    }

    /** Resumes any non-terminal pairing operation persisted for the active account when reopening Pairing. */
    private fun resumePersistedPairingIfAny() {
        val account = activeAccount ?: return
        if (!canLinkFromThisDevice()) return
        if (pairingJob?.isActive == true || local.value.pairing.step != PairingStep.IDLE) return
        val saved = pairingStore.load(account) ?: return
        pairingAccount = account
        pairingOperation = saved.operationId to saved.generation
        local.update { it.copy(pairing = SettingsPairing(step = PairingStep.WORKING, canCancel = true)) }
        pairingJob = viewModelScope.launch {
            when (val status = security.pairingStatus(account, saved.operationId, saved.generation)) {
                is ClientResult.Ready -> if (!status.value.phase.terminal) {
                    if (!apply(status.value)) follow(account, saved.operationId, saved.generation)
                } else {
                    pairingStore.clear(account)
                    clearPairingSession()
                    local.update { it.copy(pairing = SettingsPairing()) }
                }
                is ClientResult.Failed -> {
                    if (status.problem.statusName in TERMINAL_PAIRING_ERRORS) pairingStore.clear(account)
                    clearPairingSession()
                    local.update { it.copy(pairing = SettingsPairing()) }
                }
                is ClientResult.Unavailable -> {
                    clearPairingSession()
                    local.update { it.copy(pairing = SettingsPairing()) }
                }
            }
        }
    }

    /** Follows the SDK's pairing state until the ceremony needs this phone or ends. */
    private suspend fun follow(account: String, operationId: String, generation: ULong, preservedProblem: UiText? = null) {
        var pendingActionProblem = preservedProblem
        while (true) {
            var pollDelay = PAIRING_POLL_MILLIS
            when (val read = security.pairingStatus(account, operationId, generation)) {
                is ClientResult.Ready -> {
                    val state = read.value
                    val expired = state.phase == PairingPhase.INVITED &&
                        state.expiresAt > 0L &&
                        System.currentTimeMillis() / 1_000L >= state.expiresAt
                    if (expired) {
                        eraseInvitation()
                        withBusyRetry { security.cancelPairing(account, operationId, generation) }
                        pairingStore.clear(account)
                        clearPairingSession()
                        pairing {
                            SettingsPairing(
                                step = PairingStep.ENDED,
                                ended = PairingEnd.EXPIRED,
                                result = PairingWireResult.EXPIRED
                            )
                        }
                        return
                    }
                    val stop = apply(state, preservedProblem = pendingActionProblem)
                    pendingActionProblem = null
                    if (stop) return
                }
                is ClientResult.Failed -> {
                    if (read.problem.statusName == PAIRING_BUSY) {
                        val waitMs = (read.problem.retryAfterSecs ?: 2L).coerceIn(1L, MAX_BUSY_WAIT_SECS) * 1_000L
                        pollDelay = maxOf(PAIRING_POLL_MILLIS, waitMs)
                    } else if (read.problem.outcome == ClientOutcome.REFUSED) {
                        eraseInvitation()
                        pairingStore.clear(account)
                        clearPairingSession()
                        pairing {
                            it.copy(
                                step = PairingStep.ENDED,
                                ended = PairingEnd.FAILED,
                                result = read.problem.statusName,
                                problem = read.problem.pairingMessage()
                            )
                        }
                        return
                    } else {
                        pairing { it.copy(problem = read.problem.pairingMessage()) }
                    }
                }
                is ClientResult.Unavailable -> {
                    eraseInvitation()
                    clearPairingSession()
                    pairing { it.copy(step = PairingStep.ENDED, ended = PairingEnd.FAILED, problem = read.reason.message()) }
                    return
                }
            }
            delay(pollDelay)
        }
    }

    /** Shows [state]; true when following stops (this phone must act, or the ceremony ended). */
    private fun apply(state: PairingState, preservedProblem: UiText? = null): Boolean {
        val previousState = pairingState
        val currentStep = local.value.pairing.step
        pairingState = state
        if (state.phase != PairingPhase.INVITED) eraseInvitation()
        val step = when {
            state.phase.terminal -> PairingStep.ENDED
            state.phase == PairingPhase.SAS_PENDING && state.emojiIndices != null -> PairingStep.COMPARE
            state.phase == PairingPhase.PROPOSAL_PENDING && state.proposalHash != null -> PairingStep.REVIEW
            state.phase == PairingPhase.INVITED && invitation != null -> PairingStep.INVITED
            else -> PairingStep.WORKING
        }
        val ended = when (state.phase) {
            PairingPhase.COMPLETED -> PairingEnd.COMPLETED
            PairingPhase.CANCELLED -> PairingEnd.CANCELLED
            PairingPhase.EXPIRED -> PairingEnd.EXPIRED
            PairingPhase.REJECTED -> PairingEnd.REJECTED
            else -> null
        }
        val finishing = state.phase in FINISHING_PHASES || state.result == PairingWireResult.PUBLICATION_PENDING
        val keepProblem = preservedProblem != null &&
            step != PairingStep.ENDED &&
            step == currentStep &&
            previousState != null &&
            state.operationId == previousState.operationId &&
            state.generation == previousState.generation &&
            state.proposalHash == previousState.proposalHash &&
            state.transcriptHash == previousState.transcriptHash
        if (step == PairingStep.ENDED) {
            pairingAccount?.let(pairingStore::clear)
            clearPairingSession()
        }
        pairing {
            it.copy(
                step = step, expiresAt = state.expiresAt, emoji = (state.emojiIndices ?: emptyList()).toPersistentList(),
                peerName = state.peerName, peerDevice = state.peerDevice, capabilities = state.capabilities.toPersistentList(),
                leaseExpiresAt = state.leaseExpiresAt, ended = ended, result = state.result,
                problem = if (keepProblem) preservedProblem else null,
                confirmApprove = false, canCancel = !finishing
            )
        }
        if (ended == PairingEnd.COMPLETED) read()
        return step == PairingStep.ENDED || step == PairingStep.COMPARE || step == PairingStep.REVIEW
    }

    private fun pairingStep(expected: PairingStep, call: suspend (String, PairingState) -> ClientResult<PairingState>) {
        val account = pairingAccount ?: return
        val state = pairingState ?: return
        if (local.value.pairing.step != expected || pairingJob?.isActive == true) return
        pairing { it.copy(step = PairingStep.WORKING, confirmApprove = false, problem = null) }
        pairingJob = viewModelScope.launch {
            when (val result = withBusyRetry { call(account, state) }) {
                is ClientResult.Ready -> if (!apply(result.value)) follow(account, state.operationId, state.generation)
                is ClientResult.Failed -> {
                    val problem = result.problem.pairingMessage()
                    pairing { it.copy(step = expected, problem = problem) }
                    if (result.problem.outcome == ClientOutcome.REFUSED && result.problem.statusName != PAIRING_BUSY) {
                        follow(account, state.operationId, state.generation, preservedProblem = problem)
                    }
                }
                is ClientResult.Unavailable -> pairing { it.copy(step = expected, problem = result.reason.message()) }
            }
        }
    }

    private fun cancelPairing() {
        val account = pairingAccount ?: return
        val step = local.value.pairing.step
        if (step == PairingStep.IDLE || step == PairingStep.ENDED) return
        pairingJob?.cancel()
        eraseInvitation()
        val (operation, generation) = pairingOperation ?: run {
            clearPairingSession()
            pairing { SettingsPairing(step = PairingStep.ENDED, ended = PairingEnd.CANCELLED) }
            return
        }
        pairing { it.copy(step = PairingStep.WORKING, confirmApprove = false, canCancel = false, problem = null) }
        pairingJob = viewModelScope.launch {
            when (val result = withBusyRetry { security.cancelPairing(account, operation, generation) }) {
                is ClientResult.Ready -> apply(result.value)
                is ClientResult.Failed -> {
                    if (result.problem.statusName in TERMINAL_PAIRING_ERRORS) pairingStore.clear(account)
                    clearPairingSession()
                    pairing { failedPairing(result.problem) }
                }
                is ClientResult.Unavailable -> {
                    pairingStore.clear(account)
                    clearPairingSession()
                    pairing {
                        it.copy(step = PairingStep.ENDED, ended = PairingEnd.FAILED, problem = result.reason.message())
                    }
                }
            }
        }
    }

    private fun clearPairingSession() {
        pairingState = null
        pairingOperation = null
        pairingAccount = null
    }

    /** Leaving the pairing page: a cancellable unfinished ceremony is cancelled at the SDK, the invitation erased. */
    private fun endPairing() {
        val currentPairing = local.value.pairing
        val step = currentPairing.step
        if (step != PairingStep.IDLE && step != PairingStep.ENDED) {
            val account = pairingAccount
            val operation = pairingOperation
            pairingJob?.cancel()
            if (currentPairing.canCancel && account != null && operation != null) {
                viewModelScope.launch {
                    val cancelled = security.cancelPairing(account, operation.first, operation.second)
                    if (cancelled is ClientResult.Ready ||
                        cancelled is ClientResult.Unavailable ||
                        (cancelled is ClientResult.Failed && cancelled.problem.statusName in TERMINAL_PAIRING_ERRORS)
                    ) {
                        pairingStore.clear(account)
                    }
                }
            }
        }
        eraseInvitation()
        pairingState = null
        pairingOperation = null
        pairingAccount = null
        local.update { it.copy(pairing = SettingsPairing()) }
    }

    private var policyJob: Job? = null
    private var reachJob: Job? = null
    private var callSettingsJob: Job? = null
    private fun readPolicy() {
        val account = activeAccount ?: return
        policyJob?.cancel()
        local.update { it.copy(privacy = it.privacy.copy(loading = true, problem = null)) }
        policyJob = viewModelScope.launch { showPolicy(security.requestPolicy(account)) }
        readReach()
        readCallSettings()
    }
    private fun writePolicy(policy: ContactRequestPolicy) {
        val account = activeAccount ?: return
        if (policyJob?.isActive == true || local.value.privacy.policy == policy) return
        local.update { it.copy(privacy = it.privacy.copy(loading = true, problem = null)) }
        policyJob = viewModelScope.launch { showPolicy(security.setRequestPolicy(account, policy)) }
    }
    private fun showPolicy(result: ClientResult<ContactRequestPolicy>) = local.update {
        it.copy(
            privacy = when (result) {
                is ClientResult.Ready -> it.privacy.copy(policy = result.value, loading = false, problem = null)
                is ClientResult.Failed -> it.privacy.copy(loading = false, problem = result.problem.message())
                is ClientResult.Unavailable -> it.privacy.copy(loading = false, problem = result.reason.message())
            }
        )
    }
    private fun readReach() {
        val account = activeAccount ?: return
        reachJob?.cancel()
        local.update { it.copy(privacy = it.privacy.copy(reachLoading = true, reachProblem = null)) }
        reachJob = viewModelScope.launch {
            val result = security.accountReach(account)
            local.update {
                it.copy(
                    privacy = when (result) {
                        is ClientResult.Ready -> it.privacy.copy(reach = result.value, reachLoading = false, reachProblem = null)
                        is ClientResult.Failed, is ClientResult.Unavailable ->
                            it.privacy.copy(reach = null, reachLoading = false, reachProblem = null)
                    }
                )
            }
        }
    }
    private fun writeReach(open: Boolean) {
        val account = activeAccount ?: return
        val current = local.value.privacy.reach ?: return
        val target = if (open) AccountReachMode.OPEN else AccountReachMode.CONTACTS_ONLY
        if (reachJob?.isActive == true || current.mode == target) return
        local.update { it.copy(privacy = it.privacy.copy(reachLoading = true, reachProblem = null)) }
        reachJob = viewModelScope.launch {
            val result = security.setAccountReach(account, target, current.revision)
            when (result) {
                is ClientResult.Ready -> local.update {
                    it.copy(privacy = it.privacy.copy(reach = result.value, reachLoading = false, reachProblem = null))
                }
                is ClientResult.Failed -> {
                    val msg = when (result.problem.check) {
                        "reach_revision_conflict" -> {
                            readReach()
                            uiText(R.string.settings_open_reach_conflict)
                        }
                        "not_authorized", "primary_required" -> uiText(R.string.settings_open_reach_primary_only)
                        else -> result.problem.message()
                    }
                    local.update { it.copy(privacy = it.privacy.copy(reachLoading = false, reachProblem = msg)) }
                }
                is ClientResult.Unavailable -> local.update {
                    it.copy(privacy = it.privacy.copy(reachLoading = false, reachProblem = result.reason.message()))
                }
            }
        }
    }
    private fun readCallSettings() {
        val account = activeAccount ?: return
        callSettingsJob?.cancel()
        local.update { it.copy(privacy = it.privacy.copy(callAlwaysRelayLoading = true, callAlwaysRelayProblem = null)) }
        callSettingsJob = viewModelScope.launch {
            val result = security.callAlwaysRelay(account)
            local.update {
                it.copy(
                    privacy = when (result) {
                        is ClientResult.Ready -> it.privacy.copy(
                            callAlwaysRelay = result.value,
                            callAlwaysRelayLoading = false,
                            callAlwaysRelayProblem = null
                        )
                        is ClientResult.Failed -> it.privacy.copy(
                            callAlwaysRelayLoading = false,
                            callAlwaysRelayProblem = result.problem.message()
                        )
                        is ClientResult.Unavailable -> it.privacy.copy(
                            callAlwaysRelay = null,
                            callAlwaysRelayLoading = false,
                            callAlwaysRelayProblem = null
                        )
                    }
                )
            }
        }
    }
    private fun writeCallAlwaysRelay(enabled: Boolean) {
        val account = activeAccount ?: return
        val current = local.value.privacy.callAlwaysRelay ?: return
        if (callSettingsJob?.isActive == true || current == enabled) return
        local.update { it.copy(privacy = it.privacy.copy(callAlwaysRelayLoading = true, callAlwaysRelayProblem = null)) }
        callSettingsJob = viewModelScope.launch {
            val result = security.setCallAlwaysRelay(account, enabled)
            local.update {
                it.copy(
                    privacy = when (result) {
                        is ClientResult.Ready -> it.privacy.copy(
                            callAlwaysRelay = result.value,
                            callAlwaysRelayLoading = false,
                            callAlwaysRelayProblem = null
                        )
                        is ClientResult.Failed -> it.privacy.copy(
                            callAlwaysRelayLoading = false,
                            callAlwaysRelayProblem = result.problem.message()
                        )
                        is ClientResult.Unavailable -> it.privacy.copy(
                            callAlwaysRelayLoading = false,
                            callAlwaysRelayProblem = result.reason.message()
                        )
                    }
                )
            }
        }
    }

    private var appLockJob: Job? = null
    private var waitJob: Job? = null

    // The account code typed into the weakening sheet: erasable digits, wiped when the sheet closes or answers.
    private val reauthCode = CharArray(AccountCode.DIGITS)
    private var reauthCount = 0

    init {
        viewModelScope.launch {
            AttendedAccountCode.waiting.collect { open ->
                if (!open) {
                    reauthCode.fill('\u0000')
                    reauthCount = 0
                }
                local.update { it.copy(appLock = it.appLock.copy(reauthOpen = open, reauthDigits = 0)) }
            }
        }
    }

    private fun reauthDigit(digit: Char?) {
        if (!AttendedAccountCode.waiting.value) return
        reauthCount = typed(reauthCode, reauthCount, digit)
        local.update { it.copy(appLock = it.appLock.copy(reauthDigits = reauthCount)) }
    }

    private fun submitReauth() {
        if (reauthCount != AccountCode.DIGITS) return
        val code = reauthCode.copyOf()
        reauthCode.fill('\u0000')
        reauthCount = 0
        local.update { it.copy(appLock = it.appLock.copy(reauthDigits = 0)) }
        // The shared request wipes what it is given when no request waits; the core wipes its copy after use.
        AttendedAccountCode.submit(code)
    }

    /** Reads the app lock of the active account. A refresh keeps what the page shows until the answer arrives. */
    private fun readAppLock() {
        val account = activeAccount ?: return
        appLockJob?.cancel()
        val availability = biometrics.availability()
        val enrolled = biometrics.isEnrolledForAccount(account)
        local.update {
            it.copy(
                appLock = it.appLock.copy(
                    loading = true,
                    problem = null,
                    biometricAvailability = availability,
                    biometricEnrolled = enrolled
                )
            )
        }
        appLockJob = viewModelScope.launch { showAppLock(security.appLockState(account)) }
    }

    /**
     * Changes the lock. Every change goes through the attended path: core asks for the account code only when the change
     * weakens the lock, and the sheet answers that request. Afterwards the page shows the state core holds now.
     */
    private fun writeAppLock(enabled: Boolean, timeoutMs: Long) {
        val account = activeAccount ?: return
        if (appLockJob?.isActive == true) return
        local.update {
            it.copy(
                appLock = it.appLock.copy(
                    loading = true,
                    problem = null,
                    reauthTurnOff = !enabled,
                    wrongCode = false,
                    notChanged = false
                )
            )
        }
        appLockJob = viewModelScope.launch {
            when (val written = security.configureAppLock(account, enabled, timeoutMs) { AttendedAccountCode.ask() }) {
                is ClientResult.Ready -> {
                    // The session's appLockEnabled (banners, capture policy) is current at once.
                    session.recheckAppLock()
                    showAppLock(security.appLockState(account))
                }
                is ClientResult.Failed -> refusedAppLock(account, written.problem)
                is ClientResult.Unavailable -> local.update {
                    it.copy(appLock = it.appLock.copy(loading = false, problem = written.reason.message()))
                }
            }
        }
    }

    /** A refused change: the stored state is read again and shown; only a typed refusal adds its line. */
    private suspend fun refusedAppLock(account: String, problem: ClientProblem) {
        showAppLock(security.appLockState(account))
        val line: (SettingsAppLock) -> SettingsAppLock = when (problem.accountCodeRefusal()) {
            AccountCodeRefusal.WRONG_CODE -> { lock -> lock.copy(wrongCode = true) }
            // Cancelled or closed: nothing is said. Timed out: the lock was not changed, and the page says so.
            AccountCodeRefusal.REAUTH_REQUIRED -> { lock -> lock.copy(notChanged = AttendedAccountCode.timedOut) }
            AccountCodeRefusal.RETRY_LATER, AccountCodeRefusal.ATTEMPTS_EXHAUSTED -> { lock -> lock }
            AccountCodeRefusal.APP_LOCK_CHANGE_BUSY -> { lock -> lock.copy(problem = uiText(R.string.settings_app_lock_busy)) }
            else -> { lock -> lock.copy(problem = problem.message()) }
        }
        local.update { it.copy(appLock = line(it.appLock)) }
    }

    private fun showAppLock(result: ClientResult<AppLockStatus>) {
        when (result) {
            is ClientResult.Ready -> {
                val status = result.value
                local.update {
                    it.copy(
                        // The sheet's own fields are kept: a refresh must not hide a sheet that still waits for the code.
                        appLock = it.appLock.copy(
                            loaded = true,
                            loading = false,
                            problem = null,
                            wrongCode = false,
                            notChanged = false,
                            enabled = status.enabled,
                            timeoutMs = status.timeoutMs,
                            unavailable = if (status.state == AppLockState.UNAVAILABLE) {
                                uiText(R.string.settings_app_lock_unavailable)
                            } else {
                                null
                            },
                            exhausted = status.codeAttemptsExhausted,
                            waitSecs = status.codeRetryAfterSecs ?: 0L,
                            biometricAvailability = biometrics.availability(),
                            biometricEnrolled = activeAccount?.let(biometrics::isEnrolledForAccount) == true
                        )
                    )
                }
                startWait(status.codeRetryAfterSecs)
            }
            is ClientResult.Failed -> local.update {
                it.copy(appLock = it.appLock.copy(loading = false, problem = result.problem.message()))
            }
            is ClientResult.Unavailable -> local.update {
                it.copy(appLock = it.appLock.copy(loading = false, problem = result.reason.message()))
            }
        }
    }

    /**
     * Counts the throttle wait down from core's figure on the monotonic clock. Nothing is stored and nothing is asked
     * again when the count ends.
     */
    private fun startWait(waitSecs: Long?) {
        waitJob?.cancel()
        if (waitSecs == null || waitSecs <= 0L) return
        val deadline = System.nanoTime() + waitSecs * 1_000_000_000L
        waitJob = viewModelScope.launch {
            while (true) {
                val left = (deadline - System.nanoTime()).coerceAtLeast(0L)
                val secs = (left + 999_999_999L) / 1_000_000_000L
                local.update { it.copy(appLock = it.appLock.copy(waitSecs = secs)) }
                if (secs == 0L) break
                delay(1_000L)
            }
        }
    }

    // The account-code change: digits live only in these arrays and are wiped on every exit.
    private val currentCode = CharArray(AccountCode.DIGITS)
    private val nextCode = CharArray(AccountCode.DIGITS)
    private val repeatCode = CharArray(AccountCode.DIGITS)
    private var currentCount = 0
    private var nextCount = 0
    private var repeatCount = 0
    private var codeJob: Job? = null
    private var usernameJob: Job? = null

    private fun codeDigit(next: Boolean, digit: Char?) {
        val form = local.value.codeChange
        if (!form.open || form.working) return
        if (next) nextCount = typed(nextCode, nextCount, digit) else currentCount = typed(currentCode, currentCount, digit)
        publishCodeForm(form)
    }

    private fun repeatDigit(digit: Char?) {
        val form = local.value.codeChange
        if (!form.open || form.working) return
        repeatCount = typed(repeatCode, repeatCount, digit)
        publishCodeForm(form)
    }

    /** Publishes the digit counts and whether the repeated code differs from the new one (only once all six are typed). */
    private fun publishCodeForm(form: SettingsCodeChange) {
        val mismatch = repeatCount == AccountCode.DIGITS && nextCount == AccountCode.DIGITS && !repeatCode.contentEquals(nextCode)
        local.update {
            it.copy(
                codeChange = form.copy(
                    currentDigits = currentCount,
                    nextDigits = nextCount,
                    repeatDigits = repeatCount,
                    mismatch = mismatch,
                    problem = null,
                    done = false
                )
            )
        }
    }
    private fun typed(buffer: CharArray, count: Int, digit: Char?): Int = when {
        digit == null -> if (count > 0) {
            buffer[count - 1] = '\u0000'
            count - 1
        } else {
            0
        }
        digit in '0'..'9' && count < buffer.size -> {
            buffer[count] = digit
            count + 1
        }
        else -> count
    }
    private fun submitCodeChange() {
        val account = activeAccount ?: return
        val form = local.value.codeChange
        val complete = currentCount == AccountCode.DIGITS && nextCount == AccountCode.DIGITS && repeatCount == AccountCode.DIGITS
        if (!form.open || form.working || !complete || !repeatCode.contentEquals(nextCode)) return
        // The repository wipes these copies; the form's own arrays are wiped right after.
        val current = currentCode.copyOf()
        val next = nextCode.copyOf()
        wipeCodes()
        local.update {
            it.copy(
                codeChange = form.copy(
                    currentDigits = 0,
                    nextDigits = 0,
                    repeatDigits = 0,
                    mismatch = false,
                    working = true,
                    problem = null
                )
            )
        }
        codeJob = viewModelScope.launch {
            val result = security.changeAccountCode(account, current, next)
            local.update {
                it.copy(
                    codeChange = when (result) {
                        is ClientResult.Ready -> SettingsCodeChange(open = false, done = true)
                        is ClientResult.Failed -> it.codeChange.copy(working = false, problem = result.problem.codeMessage())
                        is ClientResult.Unavailable -> it.codeChange.copy(working = false, problem = result.reason.message())
                    }
                )
            }
        }
    }
    private fun wipeCodes() {
        currentCode.fill('\u0000')
        nextCode.fill('\u0000')
        repeatCode.fill('\u0000')
        currentCount = 0
        nextCount = 0
        repeatCount = 0
    }

    /**
     * Claims the typed name with the recovery phrase. [phrase] is erased by the repository on every path; this view model
     * keeps only the name, the step and the typed outcome.
     */
    private fun submitUsername(phrase: CharArray) {
        val account = activeAccount
        val form = local.value.usernameClaim
        val refused = account == null || form.working || form.step != SettingsUsernameStep.PHRASE || usernameJob?.isActive == true
        if (refused || phrase.isEmpty()) {
            phrase.fill('\u0000')
            return
        }
        local.update { it.copy(usernameClaim = form.copy(working = true, problem = null, outcome = null)) }
        // ATOMIC: the body always runs, so the phrase is erased by the finally even when the scope is cancelled before start.
        usernameJob = viewModelScope.launch(start = CoroutineStart.ATOMIC) {
            try {
                val result = security.claimUsername(account, form.name, phrase)
                val ready = (result as? ClientResult.Ready)?.value
                local.update { current ->
                    when (ready) {
                        is UsernameClaimResult.Committed -> {
                            val committedName = ready.name?.takeIf { it.isNotBlank() }
                            current.copy(
                                usernameClaim = usernameOutcome(current.usernameClaim, result),
                                username = committedName?.let {
                                    uiText(R.string.settings_username_value, UiText.Untrusted(it))
                                } ?: current.username,
                                usernameState = USERNAME_STATE_COMMITTED,
                                usernameName = committedName,
                                usernameReason = null
                            )
                        }
                        UsernameClaimResult.Pending -> current.copy(
                            usernameClaim = usernameOutcome(current.usernameClaim, result),
                            username = uiText(R.string.settings_username_pending),
                            usernameState = USERNAME_STATE_PENDING,
                            usernameName = form.name.takeIf { it.isNotBlank() },
                            usernameReason = null
                        )
                        is UsernameClaimResult.Aborted -> current.copy(
                            usernameClaim = usernameOutcome(current.usernameClaim, result),
                            username = ready.reason?.takeIf { it.isNotBlank() }?.let {
                                uiText(R.string.settings_username_aborted, UiText.Data(it))
                            } ?: uiText(R.string.settings_username_aborted_plain),
                            usernameState = USERNAME_STATE_ABORTED,
                            usernameName = null,
                            usernameReason = ready.reason
                        )
                        else -> current.copy(
                            usernameClaim = usernameOutcome(current.usernameClaim, result)
                        )
                    }
                }
            } finally {
                phrase.fill('\u0000')
            }
        }
    }

    private fun usernameOutcome(form: SettingsUsernameClaim, result: ClientResult<UsernameClaimResult>): SettingsUsernameClaim =
        when (result) {
            is ClientResult.Ready -> when (val outcome = result.value) {
                UsernameClaimResult.Unchanged -> SettingsUsernameClaim(outcome = uiText(R.string.settings_username_unchanged))
                is UsernameClaimResult.Committed -> SettingsUsernameClaim(outcome = uiText(R.string.settings_username_committed))
                is UsernameClaimResult.Aborted -> SettingsUsernameClaim(
                    step = SettingsUsernameStep.PHRASE,
                    outcome = outcome.reason?.let { uiText(R.string.settings_username_aborted, UiText.Data(it)) }
                        ?: uiText(R.string.settings_username_aborted_plain)
                )
                UsernameClaimResult.Pending -> SettingsUsernameClaim(outcome = uiText(R.string.settings_username_pending))
            }
            is ClientResult.Failed -> {
                val step = when (result.problem.check) {
                    "invalid_username", "username_taken" -> SettingsUsernameStep.NAME
                    else -> SettingsUsernameStep.PHRASE
                }
                SettingsUsernameClaim(step = step, name = form.name, problem = usernameProblem(result.problem))
            }
            is ClientResult.Unavailable -> SettingsUsernameClaim(
                step = SettingsUsernameStep.PHRASE,
                name = form.name,
                problem = result.reason.message()
            )
        }

    private fun usernameProblem(problem: ClientProblem): UiText = when (problem.check) {
        "invalid_username" -> uiText(R.string.settings_username_invalid)
        "username_taken" -> uiText(R.string.settings_username_taken)
        "phrase_mismatch" -> uiText(R.string.settings_username_phrase_mismatch)
        "authentication_required" -> uiText(R.string.settings_username_auth_required)
        "rate_limited", "capacity" -> problem.retryAfterSecs?.let { uiText(R.string.settings_username_retry, UiText.Data(it.toString())) }
            ?: uiText(R.string.settings_username_directory_unreachable)
        "directory_unavailable" -> uiText(R.string.settings_username_directory_unreachable)
        else -> problem.message()
    }

    private fun closeCodeChange() {
        if (codeJob?.isActive == true) return
        wipeCodes()
        local.update { it.copy(codeChange = SettingsCodeChange()) }
    }

    override fun onCleared() {
        pairingJob?.cancel()
        deleteAccountJob?.cancel()
        diagnosticsExportJob?.cancel()
        pendingDiagnosticsExport = null
        invitation?.fill('\u0000')
        invitation = null
        invitationQr?.close()
        invitationQr = null
        wipeCodes()
        wipeDeleteCode()
        super.onCleared()
    }

    private fun wipeDeleteCode() {
        deleteCodeDigits.fill('\u0000')
        deleteCodeLength = 0
    }

    private fun resetDeleteAuth() {
        if (deleteAccountJob?.isActive == true) return
        wipeDeleteCode()
        local.update {
            it.copy(
                accountDelete = it.accountDelete.copy(
                    step = SettingsDeleteAuthStep.OVERVIEW,
                    codeDigits = 0,
                    problem = null,
                    biometricInvalidated = false
                )
            )
        }
    }

    private fun openDeleteAccountPage() {
        val account = activeAccount ?: return
        wipeDeleteCode()
        val hasBio = biometrics.availability() == BiometricAvailability.AVAILABLE &&
            biometrics.isEnrolledForAccount(account)
        local.update {
            it.copy(
                page = SettingsPage.DELETE_ACCOUNT,
                problem = null,
                unavailable = null,
                accountDelete = it.accountDelete.copy(
                    step = SettingsDeleteAuthStep.OVERVIEW,
                    codeDigits = 0,
                    biometricAvailable = hasBio,
                    biometricInvalidated = false,
                    problem = null
                )
            )
        }
        viewModelScope.launch {
            val cap = (accounts.deleteCapability(account) as? ClientResult.Ready)?.value ?: return@launch
            if (activeAccount != account) return@launch
            local.update {
                it.copy(
                    accountDelete = it.accountDelete.copy(
                        capabilityLoaded = true,
                        localDeviceIsPrimary = cap.localDeviceIsPrimary,
                        canDeleteAccount = cap.canDeleteAccount,
                        mode = cap.mode,
                        unavailableReason = cap.unavailableReason,
                        biometricAvailable = biometrics.availability() == BiometricAvailability.AVAILABLE &&
                            biometrics.isEnrolledForAccount(account)
                    )
                )
            }
        }
    }

    private fun deleteCodeDigit(digit: Char?) {
        if (deleteAccountJob?.isActive == true) return
        if (digit == null) {
            if (deleteCodeLength > 0) {
                deleteCodeLength--
                deleteCodeDigits[deleteCodeLength] = '\u0000'
            }
        } else if (digit in '0'..'9' && deleteCodeLength < AccountCode.DIGITS) {
            deleteCodeDigits[deleteCodeLength] = digit
            deleteCodeLength++
        }
        local.update {
            it.copy(accountDelete = it.accountDelete.copy(codeDigits = deleteCodeLength, problem = null))
        }
    }

    private fun deleteAccountWithBiometrics(activity: androidx.fragment.app.FragmentActivity, copy: BiometricPromptCopy) {
        val account = activeAccount ?: return
        if (deleteAccountJob?.isActive == true) return
        deleteAccountJob = viewModelScope.launch {
            local.update { it.copy(accountDelete = it.accountDelete.copy(working = true, problem = null)) }
            try {
                when (val unsealed = biometrics.unsealAccountCode(activity, account, copy)) {
                    is BiometricUnsealResult.Unsealed -> {
                        val code = unsealed.code
                        try {
                            executeDeleteAccount(account, AccountDeleteAuthMode.REAUTH) { code.copyOf() }
                        } finally {
                            code.fill('\u0000')
                        }
                    }
                    BiometricUnsealResult.Invalidated -> {
                        local.update {
                            it.copy(
                                accountDelete = it.accountDelete.copy(
                                    working = false,
                                    biometricAvailable = false,
                                    biometricInvalidated = true,
                                    step = SettingsDeleteAuthStep.RECOVERY_PHRASE,
                                    problem = uiText(R.string.settings_delete_biometric_invalidated)
                                )
                            )
                        }
                    }
                    BiometricUnsealResult.Cancelled,
                    BiometricUnsealResult.Unavailable,
                    BiometricUnsealResult.Failed -> {
                        wipeDeleteCode()
                        local.update {
                            it.copy(
                                accountDelete = it.accountDelete.copy(
                                    working = false,
                                    step = SettingsDeleteAuthStep.CODE_KEYPAD,
                                    codeDigits = 0,
                                    problem = null
                                )
                            )
                        }
                    }
                }
            } finally {
                local.update { it.copy(accountDelete = it.accountDelete.copy(working = false)) }
            }
        }
    }

    private fun submitDeleteWithCode() {
        val account = activeAccount ?: return
        if (deleteAccountJob?.isActive == true || deleteCodeLength != AccountCode.DIGITS) return
        val code = deleteCodeDigits.copyOf()
        wipeDeleteCode()
        deleteAccountJob = viewModelScope.launch {
            local.update { it.copy(accountDelete = it.accountDelete.copy(working = true, codeDigits = 0, problem = null)) }
            try {
                executeDeleteAccount(account, AccountDeleteAuthMode.REAUTH) { code.copyOf() }
            } finally {
                code.fill('\u0000')
                local.update { it.copy(accountDelete = it.accountDelete.copy(working = false)) }
            }
        }
    }

    private fun submitDeleteWithPhrase(phrase: CharArray) {
        val account = activeAccount
        if (account == null || deleteAccountJob?.isActive == true) {
            phrase.fill('\u0000')
            return
        }
        val copy = phrase.copyOf()
        phrase.fill('\u0000')
        if (copy.isEmpty()) {
            copy.fill('\u0000')
            return
        }
        deleteAccountJob = viewModelScope.launch {
            local.update { it.copy(accountDelete = it.accountDelete.copy(working = true, problem = null)) }
            try {
                executeDeleteAccount(account, AccountDeleteAuthMode.RECOVERY_PHRASE) { copy.copyOf() }
            } finally {
                copy.fill('\u0000')
                local.update { it.copy(accountDelete = it.accountDelete.copy(working = false)) }
            }
        }
    }

    private suspend fun executeDeleteAccount(account: String, authMode: AccountDeleteAuthMode, answer: suspend () -> CharArray?) {
        when (val result = accounts.deleteAccount(account, authMode, answer)) {
            is ClientResult.Ready -> {
                session.recheckAppLock()
                leave(SettingsEvent.OpenAccount)
            }
            is ClientResult.Failed -> {
                val exhausted = result.problem.accountCodeRefusal() == AccountCodeRefusal.ATTEMPTS_EXHAUSTED
                local.update { current ->
                    current.copy(
                        accountDelete = current.accountDelete.copy(
                            codeExhausted = current.accountDelete.codeExhausted || exhausted,
                            step = if (exhausted) SettingsDeleteAuthStep.RECOVERY_PHRASE else current.accountDelete.step,
                            problem = if (exhausted) {
                                uiText(R.string.settings_delete_code_exhausted)
                            } else {
                                result.problem.deleteAccountMessage()
                            }
                        )
                    )
                }
            }
            is ClientResult.Unavailable -> {
                local.update {
                    it.copy(accountDelete = it.accountDelete.copy(problem = result.reason.message()))
                }
            }
        }
    }

    /** Refreshes `username.status` when opening or refreshing the Username page. */
    private fun readUsername() {
        val account = activeAccount ?: return
        usernameStatusJob?.cancel()
        usernameStatusJob = viewModelScope.launch {
            val result = security.usernameStatus(account)
            if (activeAccount != account) return@launch
            local.update { applyUsernameStatus(it, result) }
        }
    }

    private fun applyUsernameStatus(current: SettingsState, result: ClientResult<UsernameState>): SettingsState = when (result) {
        is ClientResult.Ready -> {
            val status = result.value
            val rendered = when (status.state) {
                USERNAME_STATE_COMMITTED -> status.name?.takeIf { it.isNotBlank() }?.let {
                    uiText(R.string.settings_username_value, UiText.Untrusted(it))
                } ?: uiText(R.string.settings_username_none)
                USERNAME_STATE_PENDING -> uiText(R.string.settings_username_pending)
                USERNAME_STATE_ABORTED -> status.reason?.takeIf { it.isNotBlank() }?.let {
                    uiText(R.string.settings_username_aborted, UiText.Data(it))
                } ?: uiText(R.string.settings_username_aborted_plain)
                else -> uiText(R.string.settings_username_none)
            }
            current.copy(
                username = rendered,
                usernameState = status.state,
                usernameName = status.name?.takeIf { it.isNotBlank() },
                usernameReason = status.reason
            )
        }
        is ClientResult.Failed -> {
            failureSentence(result.problem.code, result.problem.statusName, result.problem.check)
            current.copy(
                username = uiText(R.string.settings_username_unavailable),
                usernameState = null,
                usernameName = null,
                usernameReason = null
            )
        }
        is ClientResult.Unavailable -> current.copy(
            username = uiText(R.string.settings_username_unavailable),
            usernameState = null,
            usernameName = null,
            usernameReason = null
        )
    }

    private fun leave(event: SettingsEvent) {
        request?.cancel()
        capability?.cancel()
        diagnosticsExportJob?.cancel()
        pendingDiagnosticsExport = null
        ticket++
        clear()
        local.update { it.copy(loading = false, diagnosticsExport = SettingsDiagnosticsExport()) }
        viewModelScope.launch { channel.send(event) }
    }

    private fun push(event: SettingsEvent) {
        viewModelScope.launch { channel.send(event) }
    }
    private fun closeExit() = local.update {
        it.copy(confirmExit = null, exitAccountId = null, exitAccountName = null, exitUnderstood = false)
    }

    /**
     * Lock now: `account.app_lock.lock`. The app lock cover comes up from the app lock state, so nothing navigates here. A
     * refusal named `app_lock_disabled` means the lock is off after all: the row turns off and says "Not available yet.".
     */
    private fun lockNow() {
        val account = activeAccount ?: return
        if (!local.value.appLock.enabled) return
        capability {
            val result = security.lockApp(account)
            when {
                result is ClientResult.Ready -> session.recheckAppLock()
                result is ClientResult.Failed && result.problem.appLockDisabled() -> {
                    local.update { it.copy(appLock = it.appLock.copy(enabled = false, problem = uiText(R.string.settings_blocked_by_sdk))) }
                    return@capability ClientResult.Ready(Unit)
                }
            }
            result
        }
    }

    private fun capability(call: suspend () -> ClientResult<Unit>) {
        capability?.cancel()
        val expected = ticket
        val generation = session.status.value.generation
        capability = viewModelScope.launch {
            current(expected, generation)
            val result = call()
            current(expected, generation)
            when (result) {
                is ClientResult.Ready -> Unit
                is ClientResult.Failed -> local.update { it.copy(problem = result.problem.message()) }
                is ClientResult.Unavailable -> local.update { it.copy(unavailable = result.reason.message()) }
            }
        }
    }
    private suspend fun account(expected: Long, generation: Long, required: String? = null): AccountSummary? {
        val result = accounts.list()
        current(expected, generation)
        when (result) {
            is ClientResult.Failed -> {
                clear(problem = result.problem.message())
                return null
            }
            is ClientResult.Unavailable -> {
                clear(unavailable = result.reason.message())
                return null
            }
            is ClientResult.Ready -> {
                val selected = result.value.accounts.find { it.id == result.value.activeId && it.unlocked }
                if (selected == null) {
                    clear(required = true)
                    return null
                }
                if (required != null && selected.id != required) {
                    clear(problem = uiText(R.string.settings_account_changed))
                    return null
                }
                return selected
            }
        }
    }
    private fun clear(problem: UiText? = null, unavailable: UiText? = null, required: Boolean = false) {
        activeAccount = null
        usernameStatusJob?.cancel()
        if (local.value.page == SettingsPage.PAIRING || local.value.pairing.step != PairingStep.IDLE) {
            endPairing()
        }
        local.update {
            it.copy(
                page = if (it.page == SettingsPage.PAIRING) SettingsPage.DEVICES else it.page,
                accountId = null, accountLabel = null, accountShortId = null,
                username = null, usernameState = null, usernameName = null, usernameReason = null,
                devices = persistentListOf(),
                devicesLoaded = false, status = null, statusProblem = null, deviceProblem = null,
                problem = problem, unavailable = unavailable, accountRequired = required,
                networkingRecovery = false, confirmNetworkingRecovery = false,
                accountDelete = SettingsAccountDelete()
            )
        }
    }

    /**
     * Reads the account, its status and its devices. A refresh keeps what the screen shows (and its actions usable)
     * until the new answer replaces it: the screen refreshes on every resume, and blanking the account there disabled
     * Lock, Sign out and Remove for the length of a read, so a tap in that window was silently dropped. A refresh
     * does not retire a running account action either; only leaving the page or a new session does ([ticket]).
     */
    private fun read() {
        if (!session.status.value.isLive()) return
        val expected = ticket
        val serial = ++reads
        clientDebugEvent("settings.read.ticket:" + expected + ".serial:" + serial)
        val generation = session.status.value.generation
        if (activeAccount == null) {
            accounts.cachedActiveAccount()?.let { cached ->
                val avatarBusy = avatarJob?.isActive == true || local.value.avatar.working
                val cachedOwn = if (avatarBusy) null else avatars.cachedOwn(cached.id)
                if (cachedOwn != null) avatarRevision = cachedOwn.revision
                local.update {
                    it.copy(
                        accountId = cached.id,
                        accountLabel = cached.label.orEmpty(),
                        accountShortId = shortAccountId(cached.id),
                        accountRequired = false,
                        avatar = if (cachedOwn != null) {
                            SettingsAvatar(localPath = cachedOwn.localPath, hasAvatar = cachedOwn.hasAvatar)
                        } else {
                            it.avatar
                        }
                    )
                }
            }
        }
        local.update { it.copy(loading = true, problem = null, unavailable = null) }
        request = viewModelScope.launch {
            try {
                val selected = account(expected, generation) ?: return@launch
                if (activeAccount != null && activeAccount != selected.id) {
                    clear()
                }
                activeAccount = selected.id
                val avatarGenBefore = avatarGeneration
                val avatarBusyBefore = avatarJob?.isActive == true || local.value.avatar.working
                val cachedOwnAvatar = if (avatarBusyBefore) null else avatars.cachedOwn(selected.id)
                if (cachedOwnAvatar != null) {
                    avatarRevision = cachedOwnAvatar.revision
                }
                local.update {
                    it.copy(
                        accountId = selected.id,
                        accountLabel = selected.label.orEmpty(),
                        accountShortId = shortAccountId(selected.id),
                        accountRequired = false,
                        avatar = if (cachedOwnAvatar != null) {
                            SettingsAvatar(
                                localPath = cachedOwnAvatar.localPath,
                                hasAvatar = cachedOwnAvatar.hasAvatar
                            )
                        } else {
                            it.avatar
                        }
                    )
                }
                readUsername()
                val (status, rows, recovery, deleteCap, ownAvatar) = coroutineScope {
                    val statusDeferred = async { accountStatus.read(selected.id) }
                    val rowsDeferred = async { devices.list(selected.id) }
                    val recoveryDeferred = async { accounts.networkingRecoveryNeeded(selected.id) }
                    val deleteCapDeferred = async { accounts.deleteCapability(selected.id) }
                    val ownAvatarDeferred = async {
                        if (avatarBusyBefore) null else avatars.getOwn(selected.id, includeBytes = true)
                    }
                    ReadBundle(
                        status = statusDeferred.await(),
                        rows = rowsDeferred.await(),
                        recovery = recoveryDeferred.await(),
                        deleteCap = deleteCapDeferred.await(),
                        ownAvatar = ownAvatarDeferred.await()
                    )
                }
                current(expected, generation)
                val confirmed = account(expected, generation, selected.id) ?: return@launch
                if (serial != reads) return@launch
                activeAccount = confirmed.id
                val avatarCanUpdate = !avatarBusyBefore &&
                    avatarJob?.isActive != true &&
                    !local.value.avatar.working &&
                    avatarGeneration == avatarGenBefore &&
                    ownAvatar is ClientResult.Ready
                if (avatarCanUpdate) {
                    avatarRevision = ownAvatar.value.revision
                }
                // A page opened before the account was known reads its lock now that the account is.
                if (local.value.page == SettingsPage.APP_LOCK || local.value.page == SettingsPage.PRIVACY) readAppLock()
                local.update { current ->
                    val resolvedDevices = when (rows) {
                        is ClientResult.Ready ->
                            rows.value.map { row -> SettingsDevice(row.id, row.local, row.label, row.isPrimary) }.toPersistentList()
                        else -> persistentListOf()
                    }
                    val devicesKnowLocal = rows is ClientResult.Ready && resolvedDevices.any { it.local }
                    val devicesSayPrimary = devicesKnowLocal && resolvedDevices.any { it.local && it.isPrimary }
                    val resolvedIsPrimary = when {
                        devicesKnowLocal && !devicesSayPrimary -> false
                        deleteCap is ClientResult.Ready -> deleteCap.value.localDeviceIsPrimary
                        else -> confirmed.localDeviceIsPrimary
                    }
                    val next = current.copy(
                        // An account without a display name shows the neutral "Account" and its short id; an id is never a
                        // user-facing name.
                        accountId = confirmed.id,
                        accountLabel = confirmed.label.orEmpty(),
                        accountShortId = shortAccountId(confirmed.id),
                        accountRequired = false,
                        avatar = if (avatarCanUpdate) {
                            SettingsAvatar(
                                localPath = ownAvatar.value.localPath,
                                hasAvatar = ownAvatar.value.hasAvatar
                            )
                        } else {
                            current.avatar
                        },
                        devices = resolvedDevices,
                        accountDelete = current.accountDelete.copy(
                            capabilityLoaded = true,
                            localDeviceIsPrimary = resolvedIsPrimary,
                            canDeleteAccount = (deleteCap as? ClientResult.Ready)?.value?.canDeleteAccount
                                ?: confirmed.canDeleteAccount,
                            mode = (deleteCap as? ClientResult.Ready)?.value?.mode
                                ?: confirmed.accountDeleteMode,
                            unavailableReason = (deleteCap as? ClientResult.Ready)?.value?.unavailableReason
                                ?: confirmed.accountDeleteUnavailableReason,
                            biometricAvailable = biometrics.availability() == BiometricAvailability.AVAILABLE &&
                                biometrics.isEnrolledForAccount(confirmed.id)
                        ),
                        devicesLoaded = rows is ClientResult.Ready,
                        deviceProblem = when (rows) {
                            is ClientResult.Ready -> null
                            is ClientResult.Failed -> rows.problem.message()
                            is ClientResult.Unavailable -> rows.reason.message()
                        },
                        status = (status as? ClientResult.Ready)?.value?.presentation(),
                        networkingRecovery = (recovery as? ClientResult.Ready)?.value == true,
                        confirmNetworkingRecovery = current.confirmNetworkingRecovery && (recovery as? ClientResult.Ready)?.value == true,
                        statusProblem = when (status) {
                            is ClientResult.Ready -> null
                            is ClientResult.Failed -> status.problem.message()
                            is ClientResult.Unavailable -> status.reason.message()
                        }
                    )
                    if (next.page == SettingsPage.PAIRING && next.isLocalDeviceSecondary && next.pairing.step == PairingStep.IDLE) {
                        next.copy(page = SettingsPage.DEVICES, pairing = SettingsPairing())
                    } else {
                        next
                    }
                }
            } finally {
                if (expected == ticket && serial == reads) local.update { it.copy(loading = false) }
            }
        }
    }
    private fun uploadAvatar(rawBytes: ByteArray) {
        val account = activeAccount ?: return
        if (avatarJob?.isActive == true) return
        avatarGeneration++
        local.update { it.copy(avatar = it.avatar.copy(working = true, confirmRemove = false, problem = null)) }
        avatarJob = viewModelScope.launch {
            try {
                val png = withContext(Dispatchers.Default) { AvatarImageCodec.encodeSquarePng(rawBytes) }
                if (png == null) {
                    local.update {
                        it.copy(avatar = it.avatar.copy(working = false, problem = uiText(R.string.settings_avatar_too_large)))
                    }
                    return@launch
                }
                val opId = java.util.UUID.randomUUID().toString()
                when (val result = avatars.setOwn(account, png, avatarRevision, opId)) {
                    is ClientResult.Ready -> {
                        avatarRevision = result.value.revision
                        local.update {
                            it.copy(
                                avatar = SettingsAvatar(
                                    localPath = result.value.localPath,
                                    hasAvatar = result.value.hasAvatar
                                )
                            )
                        }
                    }
                    is ClientResult.Failed -> {
                        val reason = result.problem.statusName ?: result.problem.check
                        if (reason == "avatar_conflict") {
                            val reloaded = avatars.getOwn(account, includeBytes = true)
                            if (reloaded is ClientResult.Ready) {
                                avatarRevision = reloaded.value.revision
                                local.update {
                                    it.copy(
                                        avatar = SettingsAvatar(
                                            localPath = reloaded.value.localPath,
                                            hasAvatar = reloaded.value.hasAvatar,
                                            problem = uiText(R.string.settings_avatar_conflict)
                                        )
                                    )
                                }
                                return@launch
                            }
                        }
                        local.update {
                            it.copy(avatar = it.avatar.copy(working = false, problem = result.problem.avatarMessage()))
                        }
                    }
                    is ClientResult.Unavailable -> local.update {
                        it.copy(avatar = it.avatar.copy(working = false, problem = result.reason.message()))
                    }
                }
            } finally {
                local.update { it.copy(avatar = it.avatar.copy(working = false)) }
            }
        }
    }

    private fun removeAvatar() {
        val account = activeAccount ?: return
        val rev = avatarRevision ?: return
        if (avatarJob?.isActive == true) return
        avatarGeneration++
        local.update { it.copy(avatar = it.avatar.copy(working = true, confirmRemove = false, problem = null)) }
        avatarJob = viewModelScope.launch {
            try {
                val opId = java.util.UUID.randomUUID().toString()
                when (val result = avatars.removeOwn(account, rev, opId)) {
                    is ClientResult.Ready -> {
                        avatarRevision = result.value.revision
                        local.update {
                            it.copy(
                                avatar = SettingsAvatar(
                                    localPath = null,
                                    hasAvatar = false
                                )
                            )
                        }
                    }
                    is ClientResult.Failed -> {
                        val reason = result.problem.statusName ?: result.problem.check
                        if (reason == "avatar_conflict") {
                            val reloaded = avatars.getOwn(account, includeBytes = true)
                            if (reloaded is ClientResult.Ready) {
                                avatarRevision = reloaded.value.revision
                                local.update {
                                    it.copy(
                                        avatar = SettingsAvatar(
                                            localPath = reloaded.value.localPath,
                                            hasAvatar = reloaded.value.hasAvatar,
                                            problem = uiText(R.string.settings_avatar_conflict)
                                        )
                                    )
                                }
                                return@launch
                            }
                        }
                        local.update {
                            it.copy(avatar = it.avatar.copy(working = false, problem = result.problem.avatarMessage()))
                        }
                    }
                    is ClientResult.Unavailable -> local.update {
                        it.copy(avatar = it.avatar.copy(working = false, problem = result.reason.message()))
                    }
                }
            } finally {
                local.update { it.copy(avatar = it.avatar.copy(working = false)) }
            }
        }
    }

    private suspend fun current(expected: Long, generation: Long) {
        currentCoroutineContext().ensureActive()
        if (ticket != expected || generation != session.status.value.generation || !session.status.value.isLive()) {
            clientDebugEvent(
                "settings.retired.ticket:" + expected + ".to:" + ticket + ".generation:" + generation + ".to:" +
                    session.status.value.generation + ".phase:" + session.status.value.phase
            )
            throw CancellationException("retired settings")
        }
    }
}
private fun ClientProblem.avatarMessage(): UiText = when (statusName ?: check) {
    "avatar_conflict" -> uiText(R.string.settings_avatar_conflict)
    "avatar_busy" -> uiText(R.string.settings_avatar_rate_limited)
    "avatar_too_large" -> uiText(R.string.settings_avatar_too_large)
    "avatar_invalid_image" -> uiText(R.string.settings_avatar_invalid)
    "avatar_writer_unavailable" -> uiText(R.string.settings_avatar_writer_unavailable)
    else -> message()
}

private fun ClientProblem.codeMessage(): UiText = when (statusName) {
    "not_six_digits" -> uiText(R.string.settings_code_not_six)
    "trivial_code" -> uiText(R.string.settings_code_trivial)
    SAME_CODE -> uiText(R.string.settings_code_same)
    else -> if (outcome == ClientOutcome.REFUSED) uiText(R.string.settings_code_refused) else message()
}

private fun ClientProblem.pairingMessage(fromScan: Boolean = false): UiText = when (statusName) {
    PAIRING_BUSY -> uiText(R.string.settings_pairing_busy)
    PairingWireResult.PRIMARY_REQUIRED -> uiText(R.string.settings_pairing_primary_required)
    PairingWireResult.SAS_MISMATCH -> uiText(R.string.settings_pairing_sas_mismatch)
    PairingWireResult.HEAD_CHANGED -> uiText(R.string.settings_pairing_head_changed)
    PairingWireResult.WRONG_CONTEXT -> uiText(R.string.settings_pairing_wrong_context)
    PairingWireResult.UPDATE_REQUIRED -> uiText(R.string.settings_pairing_update_required)
    PairingWireResult.VAULT_UNAVAILABLE -> uiText(R.string.settings_pairing_vault_unavailable)
    PairingWireResult.NODE_MISMATCH -> uiText(R.string.settings_pairing_node_mismatch)
    PairingWireResult.EXPIRED -> uiText(if (fromScan) R.string.settings_pairing_scan_expired else R.string.settings_pairing_expired)
    PairingWireResult.REPLAY -> uiText(R.string.settings_pairing_scan_replay)
    PairingWireResult.NOT_FOUND -> uiText(if (fromScan) R.string.settings_pairing_scan_not_found else R.string.settings_pairing_not_offered)
    else -> message()
}

/** Invitation characters drawn per chunk; chunks are numbered so they can be checked in order. */
private const val INVITATION_CHUNK = 32
private const val PAIRING_POLL_MILLIS = 2_000L
private const val PAIRING_BUSY = PairingWireResult.BUSY
private val TERMINAL_PAIRING_ERRORS = setOf(PairingWireResult.NOT_FOUND, PairingWireResult.EXPIRED, PairingWireResult.RETIRED)
private const val MAX_BUSY_WAIT_SECS = 5L
private val FINISHING_PHASES = setOf(
    PairingPhase.PREPARED,
    PairingPhase.SUBMITTED,
    PairingPhase.ACKNOWLEDGED,
    PairingPhase.LOCALLY_INSTALLED
)

/** The longest username the claim form takes, without the at sign. */
private const val MAX_USERNAME_NAME = 64
private const val USERNAME_SIGIL = '@'
private const val USERNAME_STATE_COMMITTED = "committed"
private const val USERNAME_STATE_PENDING = "pending"
private const val USERNAME_STATE_ABORTED = "aborted"

/** The model label this phone gives itself in the invitation (`display_name` and `device_label`); bounded to 64 chars. */
private val DEVICE_NAME: String = defaultPairingDeviceName(android.os.Build.MANUFACTURER, android.os.Build.MODEL)
private fun ClientProblem.message(): UiText = if (outcome == ClientOutcome.UNKNOWN) {
    uiText(R.string.settings_unknown_outcome)
} else {
    failureSentence(code, statusName, check)
}
private fun UnavailableReason.message(): UiText = uiText(
    when (this) {
        UnavailableReason.FEATURE_NOT_INSTALLED -> R.string.settings_action_missing
        UnavailableReason.UNSUPPORTED_BY_CORE -> R.string.settings_sdk_missing
        UnavailableReason.CUSTODY_PROVIDER_REQUIRED -> R.string.settings_custody_missing
    }
)
private fun AccountStatus.presentation() = SettingsStatus(
    uiText(
        when (sessions) {
            SecureSessions.READY -> R.string.settings_session_ready
            SecureSessions.REESTABLISHING -> R.string.settings_session_reestablishing
            SecureSessions.UNKNOWN -> R.string.settings_status_unknown
        }
    ),
    uiText(
        when (sync) {
            SyncPhase.RUNNING -> R.string.settings_sync_running
            SyncPhase.IDLE -> R.string.settings_sync_idle
            SyncPhase.ERROR -> R.string.settings_sync_error
            SyncPhase.NOT_RECORDED -> R.string.settings_not_recorded
            SyncPhase.UNKNOWN -> R.string.settings_status_unknown
        }
    ),
    uiText(
        when (node) {
            NodeHealth.CONNECTED -> R.string.settings_node_connected
            NodeHealth.UNAVAILABLE -> R.string.settings_node_unavailable
            NodeHealth.NOT_RECORDED -> R.string.settings_not_recorded
            NodeHealth.UNKNOWN -> R.string.settings_status_unknown
        }
    ),
    lastRun?.let { UiText.DateTime(it) } ?: uiText(R.string.settings_not_recorded)
)

private data class ReadBundle(
    val status: ClientResult<AccountStatus>,
    val rows: ClientResult<List<DeviceSummary>>,
    val recovery: ClientResult<Boolean>,
    val deleteCap: ClientResult<AccountDeleteCapability>,
    val ownAvatar: ClientResult<OwnAvatarState>?
)

private fun ClientProblem.appLockDisabled() = statusName == "app_lock_disabled" || check == "app_lock_disabled"

private fun ClientProblem.deleteAccountMessage(): UiText = when (statusName ?: check) {
    "wrong_passphrase" -> uiText(R.string.settings_delete_wrong_code)
    "primary_mobile_or_recovery_phrase_required" -> uiText(R.string.settings_delete_secondary_explain)
    "primary_device_cannot_unlink_self" -> uiText(R.string.settings_unlink_primary_refused)
    else -> message()
}

internal fun diagnosticsExportFileName(nowMs: Long): String {
    val utc = java.time.Instant.ofEpochMilli(nowMs).atOffset(java.time.ZoneOffset.UTC)
    val stamp = java.time.format.DateTimeFormatterBuilder()
        .appendValue(java.time.temporal.ChronoField.YEAR, 4)
        .appendValue(java.time.temporal.ChronoField.MONTH_OF_YEAR, 2)
        .appendValue(java.time.temporal.ChronoField.DAY_OF_MONTH, 2)
        .appendLiteral('T')
        .appendValue(java.time.temporal.ChronoField.HOUR_OF_DAY, 2)
        .appendValue(java.time.temporal.ChronoField.MINUTE_OF_HOUR, 2)
        .appendValue(java.time.temporal.ChronoField.SECOND_OF_MINUTE, 2)
        .appendLiteral('Z')
        .toFormatter(java.util.Locale.ROOT)
        .format(utc)
    return "ramflux-diagnostics-$stamp.json"
}
