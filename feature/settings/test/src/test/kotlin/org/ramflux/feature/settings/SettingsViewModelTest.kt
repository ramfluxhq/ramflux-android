// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.settings
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestWatcher
import org.junit.runner.Description
import org.ramflux.data.*
import org.ramflux.designsystem.uiText
import org.ramflux.feature.settings.impl.R
@OptIn(ExperimentalCoroutinesApi::class)
class SettingsViewModelTest {
    @get:Rule val main = object : TestWatcher() {
        override fun starting(description: Description) {
            Dispatchers.setMain(StandardTestDispatcher())
        }
        override fun finished(description: Description) {
            Dispatchers.resetMain()
        }
    }
    private fun TestScope.observe(vm: SettingsViewModel) {
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect() }
    }
    private fun failure() = ClientResult.Failed(ClientProblem(ClientFailureKind.STORAGE, 8, ClientOutcome.NONE))

    @Test fun failedLanguageWriteKeepsStoredSelectionAndNeverClaimsApplied() = runTest(timeout = 5.seconds) {
        val language = FakeSettingsLanguage().apply {
            result = ClientResult.Failed(ClientProblem(ClientFailureKind.STORAGE, 8, ClientOutcome.NONE))
        }
        val vm = SettingsViewModel(
            FakeSettingsAccounts(),
            FakeDeviceDirectory(),
            FakeAccountStatus(),
            FakeSettingsAppearance(),
            FakeSettingsSession(),
            language,
            FakeAccountSecurity()
        )
        observe(vm)
        runCurrent()
        vm.onAction(SettingsAction.Language(AppLanguage("zh-CN")))
        runCurrent()
        assertEquals(AppLanguage.SYSTEM, vm.state.value.savedLanguage)
        assertEquals(AppLanguage("zh-CN"), vm.state.value.selectedLanguage)
        vm.onAction(SettingsAction.ApplyLanguage)
        runCurrent()
        assertEquals(AppLanguage.SYSTEM, vm.state.value.savedLanguage)
        assertNotNull(vm.state.value.problem)
        assertFalse(vm.state.value.savingLanguage)
    }

    @Test fun appearanceCanChangeWithoutAccountAndDoesNotRepeatPrivateReads() = runTest(timeout = 5.seconds) {
        val accounts = FakeSettingsAccounts().apply { result = ClientResult.Ready(AccountCatalog(emptyList(), null)) }
        val devices = FakeDeviceDirectory()
        val status = FakeAccountStatus()
        val preferences = FakeSettingsAppearance()
        val vm =
            SettingsViewModel(accounts, devices, status, preferences, FakeSettingsSession(), FakeSettingsLanguage(), FakeAccountSecurity())
        observe(vm)
        runCurrent()
        assertTrue(vm.state.value.accountRequired)
        assertEquals(0, devices.reads)
        vm.onAction(SettingsAction.Page(SettingsPage.APPEARANCE))
        vm.onAction(SettingsAction.Theme("dark"))
        runCurrent()
        assertEquals("dark", vm.state.value.selectedTheme)
        assertEquals(1, accounts.reads)
        assertEquals(0, status.reads)
        vm.onAction(SettingsAction.Theme(null))
        runCurrent()
        assertNull(vm.state.value.selectedTheme)
    }

    @Test fun failedPreferenceCommitKeepsPreviousSelectionAndVisibleError() = runTest(timeout = 5.seconds) {
        val preferences = FakeSettingsAppearance().apply { result = failure() }
        val vm =
            SettingsViewModel(
                FakeSettingsAccounts(),
                FakeDeviceDirectory(),
                FakeAccountStatus(),
                preferences,
                FakeSettingsSession(),
                FakeSettingsLanguage(),
                FakeAccountSecurity()
            )
        observe(vm)
        runCurrent()
        vm.onAction(SettingsAction.Theme("dark"))
        runCurrent()
        assertNull(vm.state.value.selectedTheme)
        assertNotNull(vm.state.value.problem)
        assertFalse(vm.state.value.savingTheme)
        vm.onAction(SettingsAction.Theme("unknown"))
        runCurrent()
        assertEquals(1, preferences.writes)
    }

    @Test fun failedDeviceReadNeverClaimsLoadedEmptyAndAbsentSamplesAreNotHealthy() = runTest(timeout = 5.seconds) {
        val devices = FakeDeviceDirectory().apply { listing = { failure() } }
        val vm =
            SettingsViewModel(
                FakeSettingsAccounts(),
                devices,
                FakeAccountStatus(),
                FakeSettingsAppearance(),
                FakeSettingsSession(),
                FakeSettingsLanguage(),
                FakeAccountSecurity()
            )
        observe(vm)
        runCurrent()
        assertFalse(vm.state.value.devicesLoaded)
        assertNotNull(vm.state.value.deviceProblem)
        assertEquals(uiText(R.string.settings_not_recorded), vm.state.value.status?.node)
        assertEquals(uiText(R.string.settings_not_recorded), vm.state.value.status?.sync)
    }

    @Test fun failedAccountDoesNotClaimAbsentAccountOrExposeOldDevices() = runTest(timeout = 5.seconds) {
        val accounts = FakeSettingsAccounts().apply { result = failure() }
        val devices = FakeDeviceDirectory()
        val vm =
            SettingsViewModel(
                accounts,
                devices,
                FakeAccountStatus(),
                FakeSettingsAppearance(),
                FakeSettingsSession(),
                FakeSettingsLanguage(),
                FakeAccountSecurity()
            )
        observe(vm)
        runCurrent()
        assertFalse(vm.state.value.accountRequired)
        assertNotNull(vm.state.value.problem)
        assertTrue(vm.state.value.devices.isEmpty())
        assertEquals(0, devices.reads)
    }

    @Test fun changedAccountAndClosedSessionFenceLateDeviceRows() = runTest(timeout = 5.seconds) {
        val barrier = CompletableDeferred<Unit>()
        val accounts = FakeSettingsAccounts()
        val session = FakeSettingsSession()
        val devices = FakeDeviceDirectory().apply {
            listing = {
                withContext(NonCancellable) { barrier.await() }
                ClientResult.Ready(listOf(DeviceSummary("private", true, 1u)))
            }
        }
        val vm =
            SettingsViewModel(
                accounts,
                devices,
                FakeAccountStatus(),
                FakeSettingsAppearance(),
                session,
                FakeSettingsLanguage(),
                FakeAccountSecurity()
            )
        observe(vm)
        runCurrent()
        accounts.result = ClientResult.Ready(AccountCatalog(listOf(AccountSummary("b", "Other", true, "unlocked")), "b"))
        barrier.complete(Unit)
        runCurrent()
        assertTrue(vm.state.value.devices.isEmpty())
        assertNotNull(vm.state.value.problem)
        assertFalse(vm.state.value.accountRequired)
        vm.onAction(SettingsAction.Refresh)
        runCurrent()
        assertTrue(vm.state.value.devicesLoaded)
        session.background()
        runCurrent()
        assertTrue(vm.state.value.devices.isEmpty())
        assertNull(vm.state.value.accountLabel)
    }

    @Test fun backupAndRevokeStayTypedUnavailableWithoutOptimisticDeviceRemoval() = runTest(timeout = 5.seconds) {
        val devices = FakeDeviceDirectory().apply {
            listing = {
                ClientResult.Ready(
                    listOf(
                        DeviceSummary("local", true, 1u, isPrimary = true),
                        DeviceSummary("other", false, 2u, isPrimary = false)
                    )
                )
            }
        }
        val vm =
            SettingsViewModel(
                FakeSettingsAccounts(),
                devices,
                FakeAccountStatus(),
                FakeSettingsAppearance(),
                FakeSettingsSession(),
                FakeSettingsLanguage(),
                FakeAccountSecurity()
            )
        observe(vm)
        runCurrent()
        vm.onAction(SettingsAction.Revoke("local"))
        runCurrent()
        assertEquals(0, devices.revokes)
        vm.onAction(SettingsAction.Revoke("other"))
        runCurrent()
        assertEquals("nothing is revoked before confirmation", 0, devices.revokes)
        assertEquals("other", vm.state.value.confirmRevoke)
        vm.onAction(SettingsAction.CancelRevoke)
        runCurrent()
        assertNull(vm.state.value.confirmRevoke)
        assertEquals(0, devices.revokes)
        vm.onAction(SettingsAction.Revoke("other"))
        vm.onAction(SettingsAction.ConfirmRevoke)
        runCurrent()
        assertEquals(1, devices.revokes)
        assertEquals(2, vm.state.value.devices.size)
        assertNotNull(vm.state.value.unavailable)
    }

    private fun vm(
        accounts: FakeSettingsAccounts = FakeSettingsAccounts(),
        session: FakeSettingsSession = FakeSettingsSession(),
        security: FakeAccountSecurity = FakeAccountSecurity()
    ) = SettingsViewModel(
        accounts,
        FakeDeviceDirectory(),
        FakeAccountStatus(),
        FakeSettingsAppearance(),
        session,
        FakeSettingsLanguage(),
        security
    )

    @Test fun lockNowCallsTheAppLockAndLeavesTheCoverToTheSessionState() = runTest(timeout = 5.seconds) {
        val accounts = FakeSettingsAccounts()
        val session = FakeSettingsSession()
        val security = FakeAccountSecurity()
        val vm = vm(accounts, session, security)
        observe(vm)
        runCurrent()
        val events = mutableListOf<SettingsEvent>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.events.collect { events.add(it) } }
        vm.onAction(SettingsAction.Page(SettingsPage.APP_LOCK))
        runCurrent()
        vm.onAction(SettingsAction.Lock)
        runCurrent()
        assertEquals(listOf("lock-app:a"), security.calls.filter { it.startsWith("lock-app") })
        assertTrue("account.lock is not used", accounts.locked.isEmpty())
        assertEquals(1, session.rechecks)
        assertTrue("the cover comes up, Settings does not navigate", events.isEmpty())
    }

    @Test fun lockNowRefusedAsDisabledTurnsOffAndSaysNotAvailableYet() = runTest(timeout = 5.seconds) {
        val security = FakeAccountSecurity().apply {
            lockApp = ClientResult.Failed(
                ClientProblem(ClientFailureKind.FAILED, 16, ClientOutcome.REFUSED, statusName = "app_lock_disabled")
            )
        }
        val session = FakeSettingsSession()
        val vm = vm(session = session, security = security)
        observe(vm)
        runCurrent()
        vm.onAction(SettingsAction.Page(SettingsPage.APP_LOCK))
        runCurrent()
        vm.onAction(SettingsAction.Lock)
        runCurrent()
        assertFalse(vm.state.value.appLock.enabled)
        assertEquals(uiText(R.string.settings_blocked_by_sdk), vm.state.value.appLock.problem)
        assertNull(vm.state.value.problem)
        assertEquals(0, session.rechecks)
    }

    @Test fun lockNowDoesNothingWhileTheAppLockIsOff() = runTest(timeout = 5.seconds) {
        val security = FakeAccountSecurity().apply { appLock = ClientResult.Ready(AppLockStatus(false, 0L, AppLockState.UNLOCKED)) }
        val vm = vm(security = security)
        observe(vm)
        runCurrent()
        vm.onAction(SettingsAction.Page(SettingsPage.APP_LOCK))
        runCurrent()
        vm.onAction(SettingsAction.Lock)
        runCurrent()
        assertTrue(security.calls.none { it.startsWith("lock-app") })
    }

    @Test fun removeNeedsTheBoxActsOnTheFixedAccountAndNamesTheToast() = runTest(timeout = 5.seconds) {
        val accounts = FakeSettingsAccounts()
        val vm = vm(accounts)
        observe(vm)
        runCurrent()
        val events = mutableListOf<SettingsEvent>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.events.collect { events.add(it) } }
        vm.onAction(SettingsAction.AccountExit(SettingsAccountExit.REMOVE))
        runCurrent()
        assertEquals("a", vm.state.value.exitAccountId)
        assertEquals("Work", vm.state.value.exitAccountName)
        vm.onAction(SettingsAction.ConfirmAccountExit)
        runCurrent()
        assertTrue("without the box nothing is removed", accounts.removed.isEmpty())
        assertNull(vm.state.value.confirmExit)
        vm.onAction(SettingsAction.AccountExit(SettingsAccountExit.REMOVE))
        runCurrent()
        assertFalse(vm.state.value.exitUnderstood)
        vm.onAction(SettingsAction.ExitUnderstood(true))
        accounts.result = ClientResult.Ready(AccountCatalog(listOf(AccountSummary("a", "Renamed", true, "unlocked")), "a"))
        vm.onAction(SettingsAction.Refresh)
        runCurrent()
        assertEquals("the name stays the one fixed at open", "Work", vm.state.value.exitAccountName)
        vm.onAction(SettingsAction.ConfirmAccountExit)
        runCurrent()
        assertEquals(listOf("a"), accounts.removed)
        assertEquals("the app window names the account the confirmation showed", listOf<String?>("Work"), accounts.announced)
        assertEquals(listOf(SettingsEvent.OpenAccount), events)
        assertFalse(vm.state.value.exitUnderstood)
    }

    @Test fun removeIsRefusedWhenTheActiveAccountMovedAwayFromTheFixedTarget() = runTest(timeout = 5.seconds) {
        val accounts = FakeSettingsAccounts()
        val vm = vm(accounts)
        observe(vm)
        runCurrent()
        vm.onAction(SettingsAction.AccountExit(SettingsAccountExit.REMOVE))
        vm.onAction(SettingsAction.ExitUnderstood(true))
        accounts.result = ClientResult.Ready(AccountCatalog(listOf(AccountSummary("b", "Other", true, "unlocked")), "b"))
        vm.onAction(SettingsAction.Refresh)
        runCurrent()
        vm.onAction(SettingsAction.ConfirmAccountExit)
        runCurrent()
        assertTrue(accounts.removed.isEmpty())
        assertNull(vm.state.value.confirmExit)
    }

    @Test fun navigationIsOneShotAndBackFromSubpageStaysInModule() = runTest(timeout = 5.seconds) {
        val vm =
            SettingsViewModel(
                FakeSettingsAccounts(),
                FakeDeviceDirectory(),
                FakeAccountStatus(),
                FakeSettingsAppearance(),
                FakeSettingsSession(),
                FakeSettingsLanguage(),
                FakeAccountSecurity()
            )
        observe(vm)
        runCurrent()
        val events = mutableListOf<SettingsEvent>()
        val collection = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.events.collect { events.add(it) } }
        vm.onAction(SettingsAction.Page(SettingsPage.DEVICES))
        vm.onAction(SettingsAction.Back)
        runCurrent()
        assertEquals(SettingsPage.GENERAL, vm.state.value.page)
        assertTrue(events.isEmpty())
        vm.onAction(SettingsAction.Connections)
        runCurrent()
        assertEquals(listOf(SettingsEvent.Connections), events)
        collection.cancel()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.events.collect { events.add(it) } }
        runCurrent()
        assertEquals(1, events.size)
    }

    @Test fun immediateMainStartupRetainsAccountForSubsequentDeviceAction() = runTest(timeout = 5.seconds) {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        val devices = FakeDeviceDirectory().apply {
            listing = {
                ClientResult.Ready(
                    listOf(
                        DeviceSummary("local", true, 1u, isPrimary = true),
                        DeviceSummary("other", false, 2u, isPrimary = false)
                    )
                )
            }
        }
        val vm =
            SettingsViewModel(
                FakeSettingsAccounts(),
                devices,
                FakeAccountStatus(),
                FakeSettingsAppearance(),
                FakeSettingsSession(),
                FakeSettingsLanguage(),
                FakeAccountSecurity()
            )
        observe(vm)
        runCurrent()
        vm.onAction(SettingsAction.Revoke("other"))
        runCurrent()
        assertEquals("nothing is revoked before confirmation", 0, devices.revokes)
        assertEquals("other", vm.state.value.confirmRevoke)
        vm.onAction(SettingsAction.CancelRevoke)
        runCurrent()
        assertNull(vm.state.value.confirmRevoke)
        assertEquals(0, devices.revokes)
        vm.onAction(SettingsAction.Revoke("other"))
        vm.onAction(SettingsAction.ConfirmRevoke)
        runCurrent()
        assertEquals(1, devices.revokes)
        assertNotNull(vm.state.value.unavailable)
    }

    @Test fun storageOpensForTheActiveAccount() = runTest(timeout = 5.seconds) {
        val vm =
            SettingsViewModel(
                FakeSettingsAccounts(),
                FakeDeviceDirectory(),
                FakeAccountStatus(),
                FakeSettingsAppearance(),
                FakeSettingsSession(),
                FakeSettingsLanguage(),
                FakeAccountSecurity()
            )
        observe(vm)
        runCurrent()
        val events = mutableListOf<SettingsEvent>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.events.collect { events.add(it) } }
        vm.onAction(SettingsAction.Storage)
        runCurrent()
        assertEquals(listOf(SettingsEvent.Storage("a")), events)
    }

    // Glossary rule 3: Settings offers networking recovery for a restored active account whose networking is pending and
    // whose device is not authorized; it is confirmed first, and account.status is read again before the ceremony starts.
    @Test fun networkingRecoveryIsOfferedOnlyForAPendingUnauthorizedAccountAndConfirmedFirst() = runTest(timeout = 5.seconds) {
        val accounts = FakeSettingsAccounts()
        val vm = SettingsViewModel(
            accounts,
            FakeDeviceDirectory(),
            FakeAccountStatus(),
            FakeSettingsAppearance(),
            FakeSettingsSession(),
            FakeSettingsLanguage(),
            FakeAccountSecurity()
        )
        val events = mutableListOf<SettingsEvent>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.events.toList(events) }
        observe(vm)
        runCurrent()
        assertEquals("a", accounts.recoveryReads.last())
        assertFalse(vm.state.value.networkingRecovery)
        vm.onAction(SettingsAction.RecoverNetworking)
        vm.onAction(SettingsAction.ConfirmRecoverNetworking)
        runCurrent()
        assertFalse(vm.state.value.confirmNetworkingRecovery)
        assertTrue("nothing starts for an authorized or live account", events.none { it is SettingsEvent.Recover })

        accounts.recovery = ClientResult.Ready(true)
        vm.onAction(SettingsAction.Refresh)
        runCurrent()
        assertTrue(vm.state.value.networkingRecovery)
        vm.onAction(SettingsAction.ConfirmRecoverNetworking)
        runCurrent()
        assertTrue("no ceremony without the confirmation", events.none { it is SettingsEvent.Recover })
        vm.onAction(SettingsAction.RecoverNetworking)
        runCurrent()
        assertTrue(vm.state.value.confirmNetworkingRecovery)
        vm.onAction(SettingsAction.DismissRecoverNetworking)
        runCurrent()
        assertFalse(vm.state.value.confirmNetworkingRecovery)
        vm.onAction(SettingsAction.RecoverNetworking)
        vm.onAction(SettingsAction.ConfirmRecoverNetworking)
        runCurrent()
        assertEquals(listOf<SettingsEvent>(SettingsEvent.Recover("a")), events.filterIsInstance<SettingsEvent.Recover>())

        // Recovered elsewhere meanwhile: the second read says no, so nothing starts and the entry goes.
        vm.onAction(SettingsAction.RecoverNetworking)
        accounts.recovery = ClientResult.Ready(false)
        vm.onAction(SettingsAction.ConfirmRecoverNetworking)
        runCurrent()
        assertEquals(1, events.filterIsInstance<SettingsEvent.Recover>().size)
        assertFalse(vm.state.value.networkingRecovery)
    }

    @Test fun privacyPageReadsAndTogglesCallAlwaysRelayAndKeepsStateOnFailure() = runTest(timeout = 5.seconds) {
        val security = FakeAccountSecurity()
        val vm = SettingsViewModel(
            FakeSettingsAccounts(),
            FakeDeviceDirectory(),
            FakeAccountStatus(),
            FakeSettingsAppearance(),
            FakeSettingsSession(),
            FakeSettingsLanguage(),
            security
        )
        observe(vm)
        runCurrent()
        vm.onAction(SettingsAction.Page(SettingsPage.PRIVACY))
        runCurrent()
        assertEquals(false, vm.state.value.privacy.callAlwaysRelay)
        assertFalse(vm.state.value.privacy.callAlwaysRelayLoading)
        assertNull(vm.state.value.privacy.callAlwaysRelayProblem)

        vm.onAction(SettingsAction.CallAlwaysRelay(true))
        runCurrent()
        assertEquals(true, vm.state.value.privacy.callAlwaysRelay)
        assertTrue(security.calls.contains("call-always-relay:true"))

        security.setCallAlwaysRelayResult = failure()
        vm.onAction(SettingsAction.CallAlwaysRelay(false))
        runCurrent()
        assertEquals(true, vm.state.value.privacy.callAlwaysRelay)
        assertNotNull(vm.state.value.privacy.callAlwaysRelayProblem)
    }

    @Test fun childNavigationKeepsAccountStateIntactAndPrivacyLoadsAppLock() = runTest(timeout = 5.seconds) {
        val security = FakeAccountSecurity()
        val vm = vm(security = security)
        observe(vm)
        runCurrent()
        val events = mutableListOf<SettingsEvent>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.events.collect { events.add(it) } }
        assertEquals("Work", vm.state.value.accountLabel)
        assertFalse(vm.state.value.appLock.loaded)

        // Child destinations must NOT wipe accountLabel / devices / status.
        vm.onAction(SettingsAction.Permissions)
        vm.onAction(SettingsAction.Delivery)
        vm.onAction(SettingsAction.Connections)
        vm.onAction(SettingsAction.Backup)
        vm.onAction(SettingsAction.Storage)
        runCurrent()
        assertEquals("Work", vm.state.value.accountLabel)
        assertTrue(vm.state.value.devicesLoaded)
        assertNotNull(vm.state.value.status)
        assertEquals(5, events.size)

        // Entering PRIVACY reads appLock so Privacy never lies "Off" before loaded.
        vm.onAction(SettingsAction.Page(SettingsPage.PRIVACY))
        runCurrent()
        assertTrue(vm.state.value.appLock.loaded)
        assertTrue(vm.state.value.appLock.enabled)

        // Leaving Settings via Back on GENERAL clears state cleanly.
        vm.onAction(SettingsAction.Back)
        vm.onAction(SettingsAction.Back)
        vm.onAction(SettingsAction.Back)
        runCurrent()
        assertEquals(SettingsEvent.Back, events.last())
        assertNull(vm.state.value.accountLabel)
    }

    @Test fun usernameStatusPreservesPendingAndAbortedStatesAndRefreshesOnPageEntry() = runTest(timeout = 5.seconds) {
        val security = FakeAccountSecurity().apply {
            username = ClientResult.Ready(UsernameState("alice", state = "pending"))
        }
        val vm = vm(security = security)
        observe(vm)
        runCurrent()
        assertEquals("pending", vm.state.value.usernameState)
        assertEquals(uiText(R.string.settings_username_pending), vm.state.value.username)

        security.username = ClientResult.Ready(UsernameState("alice", state = "committed"))
        vm.onAction(SettingsAction.Page(SettingsPage.USERNAME))
        runCurrent()
        assertEquals("committed", vm.state.value.usernameState)
        assertEquals("alice", vm.state.value.usernameName)
    }

    @Test fun diagnosticsExportEmitsSaveEventAndHandlesSavedCancelledAndFailureCleanly() = runTest(timeout = 5.seconds) {
        val status = FakeAccountStatus()
        val vm = SettingsViewModel(
            FakeSettingsAccounts(),
            FakeDeviceDirectory(),
            status,
            FakeSettingsAppearance(),
            FakeSettingsSession(),
            FakeSettingsLanguage(),
            FakeAccountSecurity()
        )
        observe(vm)
        val events = mutableListOf<SettingsEvent>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.events.collect { events.add(it) } }
        runCurrent()

        vm.onAction(SettingsAction.Page(SettingsPage.DIAGNOSTICS))
        vm.onAction(SettingsAction.ExportDiagnostics)
        runCurrent()

        assertEquals(listOf<String?>("a"), status.exportAccounts)
        val saveEvent = events.single() as SettingsEvent.SaveDiagnosticsExport
        assertTrue(saveEvent.suggestedName.startsWith("ramflux-diagnostics-"))
        assertTrue(saveEvent.suggestedName.endsWith("Z.json"))
        assertTrue(vm.state.value.diagnosticsExport.working)
        val bytes = vm.takePendingDiagnosticsExport()
        assertNotNull(bytes)
        assertNull("payload must be consumed once and cleared", vm.takePendingDiagnosticsExport())

        vm.onAction(SettingsAction.DiagnosticsExportSaved)
        runCurrent()
        assertFalse(vm.state.value.diagnosticsExport.working)
        assertTrue(vm.state.value.diagnosticsExport.saved)
        assertNull(vm.state.value.diagnosticsExport.problem)

        // Cancelled SAF picker clears pending payload without raising an error banner.
        vm.onAction(SettingsAction.ExportDiagnostics)
        runCurrent()
        vm.onAction(SettingsAction.DiagnosticsExportCancelled)
        runCurrent()
        assertNull(vm.takePendingDiagnosticsExport())
        assertFalse(vm.state.value.diagnosticsExport.working)
        assertNull(vm.state.value.diagnosticsExport.problem)

        // Repository failure surfaces error banner and never emits a SaveDiagnosticsExport event.
        val countBeforeFail = events.size
        status.exportResult = failure()
        vm.onAction(SettingsAction.ExportDiagnostics)
        runCurrent()
        assertEquals(countBeforeFail, events.size)
        assertFalse(vm.state.value.diagnosticsExport.working)
        assertFalse(vm.state.value.diagnosticsExport.saved)
        assertNotNull(vm.state.value.diagnosticsExport.problem)
    }

    @Test fun diagnosticsExportStillWorksWithoutAnOpenAccount() = runTest(timeout = 5.seconds) {
        val accounts = FakeSettingsAccounts().apply { result = ClientResult.Ready(AccountCatalog(emptyList(), null)) }
        val status = FakeAccountStatus()
        val vm = SettingsViewModel(
            accounts,
            FakeDeviceDirectory(),
            status,
            FakeSettingsAppearance(),
            FakeSettingsSession(),
            FakeSettingsLanguage(),
            FakeAccountSecurity()
        )
        observe(vm)
        val events = mutableListOf<SettingsEvent>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.events.collect { events.add(it) } }
        runCurrent()

        vm.onAction(SettingsAction.Page(SettingsPage.DIAGNOSTICS))
        vm.onAction(SettingsAction.ExportDiagnostics)
        runCurrent()

        assertEquals(listOf<String?>(null), status.exportAccounts)
        assertTrue(events.single() is SettingsEvent.SaveDiagnosticsExport)
        vm.onAction(SettingsAction.DiagnosticsExportFailed)
        runCurrent()
        assertFalse(vm.state.value.diagnosticsExport.working)
        assertNotNull(vm.state.value.diagnosticsExport.problem)
    }

    @Test fun accountRevisionRefreshesSettingsAndClearsAccountRequired() = runTest(timeout = 5.seconds) {
        val accounts = FakeSettingsAccounts().apply {
            result = ClientResult.Ready(AccountCatalog(listOf(AccountSummary("a", "Work", true, "unlocked")), null))
        }
        val vm = SettingsViewModel(
            accounts,
            FakeDeviceDirectory(),
            FakeAccountStatus(),
            FakeSettingsAppearance(),
            FakeSettingsSession(),
            FakeSettingsLanguage(),
            FakeAccountSecurity()
        )
        observe(vm)
        runCurrent()
        assertTrue(vm.state.value.accountRequired)
        assertNull(vm.state.value.accountLabel)
        assertFalse(vm.state.value.loading)

        // Selecting/unlocking an account emits an account revision and must clear accountRequired immediately.
        accounts.result = ClientResult.Ready(AccountCatalog(listOf(AccountSummary("a", "Work", true, "unlocked")), "a"))
        assertTrue(accounts.revisionsFlow.tryEmit(1))
        runCurrent()
        assertFalse(vm.state.value.accountRequired)
        assertEquals("Work", vm.state.value.accountLabel)
        assertFalse(vm.state.value.loading)
    }

    @Test fun diagnosticsResolvesWithoutHangingWhenNoAccountIsOpen() = runTest(timeout = 5.seconds) {
        val accounts = FakeSettingsAccounts().apply {
            result = ClientResult.Ready(AccountCatalog(listOf(AccountSummary("a", "Work", false, "locked")), null))
        }
        val vm = SettingsViewModel(
            accounts,
            FakeDeviceDirectory(),
            FakeAccountStatus(),
            FakeSettingsAppearance(),
            FakeSettingsSession(),
            FakeSettingsLanguage(),
            FakeAccountSecurity()
        )
        observe(vm)
        runCurrent()
        vm.onAction(SettingsAction.Page(SettingsPage.DIAGNOSTICS))
        runCurrent()
        assertFalse(vm.state.value.loading)
        assertTrue(vm.state.value.accountRequired)
        assertNull(vm.state.value.status)
    }

    @Test fun primaryDeviceCanRevokeSecondarySiblingsOnlyAndRefusesIfDemotedBeforeConfirm() = runTest(timeout = 5.seconds) {
        var currentDevices = listOf(
            DeviceSummary("local-primary", local = true, epoch = 1u, label = "Primary Phone", isPrimary = true),
            DeviceSummary("remote-primary", local = false, epoch = 1u, label = "Other Primary", isPrimary = true),
            DeviceSummary("remote-sibling", local = false, epoch = 3u, label = "Mac Workstation", isPrimary = false)
        )
        val devices = FakeDeviceDirectory().apply { listing = { ClientResult.Ready(currentDevices) } }
        val vm = SettingsViewModel(
            FakeSettingsAccounts(),
            devices,
            FakeAccountStatus(),
            FakeSettingsAppearance(),
            FakeSettingsSession(),
            FakeSettingsLanguage(),
            FakeAccountSecurity()
        )
        observe(vm)
        runCurrent()

        // Negative controls: local device and remote Primary device cannot enter or execute revoke.
        vm.onAction(SettingsAction.Revoke("local-primary"))
        vm.onAction(SettingsAction.ConfirmRevoke)
        runCurrent()
        assertNull(vm.state.value.confirmRevoke)
        assertEquals(0, devices.revokes)

        vm.onAction(SettingsAction.Revoke("remote-primary"))
        vm.onAction(SettingsAction.ConfirmRevoke)
        runCurrent()
        assertNull(vm.state.value.confirmRevoke)
        assertEquals(0, devices.revokes)

        // Negative control on ConfirmRevoke: if a queued sibling becomes Primary before confirmation, ConfirmRevoke refuses.
        vm.onAction(SettingsAction.Revoke("remote-sibling"))
        runCurrent()
        assertEquals("remote-sibling", vm.state.value.confirmRevoke)
        currentDevices = currentDevices.map {
            if (it.id == "remote-sibling") it.copy(isPrimary = true) else it
        }
        vm.onAction(SettingsAction.Refresh)
        runCurrent()
        vm.onAction(SettingsAction.ConfirmRevoke)
        runCurrent()
        assertNull(vm.state.value.confirmRevoke)
        assertEquals(0, devices.revokes)

        // Negative control on ConfirmRevoke: if the local device loses Primary status before confirmation, ConfirmRevoke refuses.
        currentDevices = currentDevices.map {
            if (it.id == "remote-sibling") it.copy(isPrimary = false) else it
        }
        vm.onAction(SettingsAction.Refresh)
        runCurrent()
        vm.onAction(SettingsAction.Revoke("remote-sibling"))
        runCurrent()
        assertEquals("remote-sibling", vm.state.value.confirmRevoke)
        currentDevices = currentDevices.map {
            if (it.id == "local-primary") it.copy(isPrimary = false) else it
        }
        vm.onAction(SettingsAction.Refresh)
        runCurrent()
        vm.onAction(SettingsAction.ConfirmRevoke)
        runCurrent()
        assertNull(vm.state.value.confirmRevoke)
        assertEquals(0, devices.revokes)

        // Positive control: when local IS Primary, a non-local non-primary sibling can request and confirm revocation.
        currentDevices = currentDevices.map {
            if (it.id == "local-primary") it.copy(isPrimary = true) else it
        }
        vm.onAction(SettingsAction.Refresh)
        runCurrent()
        vm.onAction(SettingsAction.Revoke("remote-sibling"))
        runCurrent()
        assertEquals("remote-sibling", vm.state.value.confirmRevoke)
        vm.onAction(SettingsAction.ConfirmRevoke)
        runCurrent()
        assertNull(vm.state.value.confirmRevoke)
        assertEquals(1, devices.revokes)
    }

    @Test fun secondaryLocalDeviceIgnoresRevokeActionsForAllPeerDevices() = runTest(timeout = 5.seconds) {
        val devices = FakeDeviceDirectory().apply {
            listing = {
                ClientResult.Ready(
                    listOf(
                        DeviceSummary("local-secondary", local = true, epoch = 2u, label = "Secondary Phone", isPrimary = false),
                        DeviceSummary("remote-primary", local = false, epoch = 1u, label = "Primary Phone", isPrimary = true),
                        DeviceSummary("remote-sibling", local = false, epoch = 3u, label = "Mac Workstation", isPrimary = false)
                    )
                )
            }
        }
        val vm = SettingsViewModel(
            FakeSettingsAccounts(),
            devices,
            FakeAccountStatus(),
            FakeSettingsAppearance(),
            FakeSettingsSession(),
            FakeSettingsLanguage(),
            FakeAccountSecurity()
        )
        observe(vm)
        runCurrent()

        for (target in listOf("local-secondary", "remote-primary", "remote-sibling")) {
            vm.onAction(SettingsAction.Revoke(target))
            vm.onAction(SettingsAction.ConfirmRevoke)
            runCurrent()
            assertNull("secondary device must ignore Revoke($target)", vm.state.value.confirmRevoke)
        }
        assertEquals(0, devices.revokes)
    }

    @Test fun slowUsernameDirectoryNeverBlocksOpenAccountHeaderOrStorageAndFailsClosedWhenLocked() = runTest(timeout = 5.seconds) {
        val usernameGate = CompletableDeferred<ClientResult<UsernameState>>()
        val slowSecurity = object : AccountSecurityRepository by FakeAccountSecurity() {
            override suspend fun usernameStatus(account: String): ClientResult<UsernameState> = usernameGate.await()
        }
        val accounts = FakeSettingsAccounts()
        val vm = SettingsViewModel(
            accounts,
            FakeDeviceDirectory(),
            FakeAccountStatus(),
            FakeSettingsAppearance(),
            FakeSettingsSession(),
            FakeSettingsLanguage(),
            slowSecurity
        )
        observe(vm)
        runCurrent()

        // Positive control: even while username.status is still blocked over the network, the open account label,
        // devices, and loading=false settle immediately so Account & Security and Storage are never falsely disabled.
        assertEquals("Work", vm.state.value.accountLabel)
        assertEquals("a", vm.state.value.accountId)
        assertFalse(vm.state.value.accountRequired)
        assertTrue(vm.state.value.devicesLoaded)
        assertFalse(vm.state.value.loading)

        // Once username.status eventually answers, the username presentation updates cleanly.
        usernameGate.complete(ClientResult.Ready(UsernameState("work_user", state = "committed")))
        runCurrent()
        assertEquals("work_user", vm.state.value.usernameName)

        // Negative control: when the account is locked / absent, accountLabel is cleared and accountRequired is true.
        accounts.result = ClientResult.Ready(AccountCatalog(listOf(AccountSummary("a", "Work", false, "locked")), null))
        vm.onAction(SettingsAction.Refresh)
        runCurrent()
        assertNull(vm.state.value.accountLabel)
        assertTrue(vm.state.value.accountRequired)
    }
}
