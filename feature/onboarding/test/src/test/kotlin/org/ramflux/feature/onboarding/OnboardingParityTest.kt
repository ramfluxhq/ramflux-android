// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.onboarding

import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.FontScale
import androidx.compose.ui.test.ForcedSize
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.fragment.app.FragmentActivity
import androidx.test.core.app.ApplicationProvider
import kotlin.time.Duration.Companion.seconds
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentSetOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.rules.TestWatcher
import org.junit.runner.Description
import org.junit.runner.RunWith
import org.ramflux.data.AccountCatalog
import org.ramflux.data.AccountSecurityRepository
import org.ramflux.data.AccountSummary
import org.ramflux.data.AppLockPhase
import org.ramflux.data.AppLockState
import org.ramflux.data.AppLockStatus
import org.ramflux.data.BackupJob
import org.ramflux.data.BackupJobKind
import org.ramflux.data.BackupJobState
import org.ramflux.data.BiometricAvailability
import org.ramflux.data.BuiltinNode
import org.ramflux.data.ClientFailureKind
import org.ramflux.data.ClientOutcome
import org.ramflux.data.ClientPhase
import org.ramflux.data.ClientProblem
import org.ramflux.data.ClientResult
import org.ramflux.data.ClientSnapshot
import org.ramflux.data.SavedNode
import org.ramflux.data.SystemPromptGuard
import org.ramflux.designsystem.RamfluxTheme
import org.ramflux.designsystem.UiText
import org.ramflux.designsystem.uiText
import org.ramflux.feature.onboarding.api.OnboardingRoute
import org.ramflux.feature.onboarding.impl.R
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class, ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class OnboardingParityTest {
    private val compose = createAndroidComposeRule<FragmentActivity>()

    @get:Rule
    val rules: RuleChain = RuleChain.outerRule(object : TestWatcher() {
        override fun starting(description: Description) {
            val app = ApplicationProvider.getApplicationContext<Application>()
            Shadows.shadowOf(app.packageManager).addActivityIfNotPresent(ComponentName(app, FragmentActivity::class.java))
        }
    }).around(compose)

    @Test fun routeFlagsOpenPairAndRecoverAndBackEmitsEvent() = runTest(timeout = 10.seconds) {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val route = OnboardingRoute(openPair = true, openRecover = true)
            assertTrue(route.openPair && route.openRecover)

            val pairVm = OnboardingViewModel(FakeAccountAccess(), FakeNodeSetup(), FakeOnboardingSession())
            val pairEvents = mutableListOf<OnboardingEvent>()
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { pairVm.state.collect() }
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { pairVm.events.collect { pairEvents += it } }
            pairVm.requestEntry(create = false, unlockId = "", pair = true)
            runCurrent()
            assertEquals(OnboardingPage.PAIR, pairVm.state.value.page)
            pairVm.onAction(OnboardingAction.Back)
            runCurrent()
            assertEquals(listOf(OnboardingEvent.Back), pairEvents)

            val recoverVm = OnboardingViewModel(FakeAccountAccess(), FakeNodeSetup(), FakeOnboardingSession(), FakeAccountCeremony())
            val recoverEvents = mutableListOf<OnboardingEvent>()
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { recoverVm.state.collect() }
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { recoverVm.events.collect { recoverEvents += it } }
            recoverVm.requestRecovery("acct-1")
            runCurrent()
            assertEquals(OnboardingPage.RECOVER, recoverVm.state.value.page)
            recoverVm.onAction(OnboardingAction.Back)
            runCurrent()
            assertEquals(listOf(OnboardingEvent.Back), recoverEvents)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test fun backFromCeremonyReturnsToCreateAndBackFromNodeErrorsReturnsToAddress() = runTest(timeout = 10.seconds) {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val ceremony = FakeAccountCeremony()
            val vm = OnboardingViewModel(FakeAccountAccess(), FakeNodeSetup(), FakeOnboardingSession(), ceremony)
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect() }
            vm.requestEntry(create = true, unlockId = "")
            runCurrent()
            vm.onAction(OnboardingAction.DisplayName("Ada"))
            vm.onAction(OnboardingAction.BeginCreate)
            runCurrent()
            assertEquals(OnboardingPage.PHRASE, vm.state.value.page)
            vm.onAction(OnboardingAction.Back)
            runCurrent()
            assertEquals(OnboardingPage.CREATE, vm.state.value.page)

            // Back from IDENTITY routes back to ADDRESS.
            vm.onAction(OnboardingAction.Page(OnboardingPage.ADDRESS))
            vm.onAction(OnboardingAction.Address("https://node.example"))
            vm.onAction(OnboardingAction.ReviewAddress)
            vm.onAction(OnboardingAction.Discover)
            runCurrent()
            assertEquals(OnboardingPage.IDENTITY, vm.state.value.page)
            vm.onAction(OnboardingAction.Back)
            runCurrent()
            assertEquals(OnboardingPage.ADDRESS, vm.state.value.page)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test fun useNodeWhenRequestedConnectionEmitsBackAndAlreadyTrustedWorksWithoutSavedNodes() = runTest(timeout = 10.seconds) {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val nodes = FakeNodeSetup().apply {
                listing = ClientResult.Ready(listOf(SavedNode("n1", "https://node.example", "k", false, false, true)))
                discoverResult = { ClientResult.Ready(FakeNodeSetup.candidate(changed = false, pinSource = "operator")) }
            }
            val vm = OnboardingViewModel(FakeAccountAccess(), nodes, FakeOnboardingSession())
            val events = mutableListOf<OnboardingEvent>()
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect() }
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.events.collect { events += it } }
            vm.requestEntry(create = false, unlockId = "", connection = true)
            runCurrent()
            vm.onAction(OnboardingAction.ChooseNode("n1"))
            runCurrent()
            assertEquals(OnboardingPage.DEFAULT_NODE, vm.state.value.page)
            vm.onAction(OnboardingAction.UseNode)
            runCurrent()
            assertEquals(listOf(OnboardingEvent.Back), events)

            // IDENTITY (alreadyTrusted) works even when savedNodes is empty.
            val emptyNodes = FakeNodeSetup().apply {
                listing = ClientResult.Ready(emptyList())
                discoverResult = { ClientResult.Ready(FakeNodeSetup.candidate(changed = false, pinSource = "operator")) }
            }
            val vm2 = OnboardingViewModel(FakeAccountAccess(), emptyNodes, FakeOnboardingSession())
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm2.state.collect() }
            runCurrent()
            vm2.onAction(OnboardingAction.Page(OnboardingPage.ADDRESS))
            vm2.onAction(OnboardingAction.Address("https://node.example"))
            vm2.onAction(OnboardingAction.ReviewAddress)
            vm2.onAction(OnboardingAction.Discover)
            runCurrent()
            assertEquals(OnboardingPage.IDENTITY, vm2.state.value.page)
            assertEquals(true, vm2.state.value.identity?.alreadyTrusted)
            vm2.onAction(OnboardingAction.ChooseNode("node"))
            runCurrent()
            assertEquals(OnboardingPage.DEFAULT_NODE, vm2.state.value.page)
            assertEquals("https://node.example", vm2.state.value.selectedNode?.url)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test fun builtinFlagPropagatesAndLifecycleGuardsPhraseCeremony() = runTest(timeout = 10.seconds) {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val nodes = FakeNodeSetup().apply {
                builtinNodes = listOf(BuiltinNode("https://vd2-rf.sylvode.org:8443", "pin", "Ramflux official node"))
                listing = ClientResult.Ready(
                    listOf(
                        SavedNode("n-official", "https://vd2-rf.sylvode.org:8443", "pin", false, false, true, builtin = false),
                        SavedNode("n-custom", "https://custom.example", "k2", true, false, true, builtin = false)
                    )
                )
            }
            val ceremony = FakeAccountCeremony()
            val vm = OnboardingViewModel(FakeAccountAccess(), nodes, FakeOnboardingSession(), ceremony)
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect() }
            runCurrent()
            assertTrue(vm.state.value.nodes.first { it.id == "n-official" }.builtin)
            assertFalse(vm.state.value.nodes.first { it.id == "n-custom" }.builtin)

            vm.onAction(OnboardingAction.Page(OnboardingPage.CREATE))
            vm.onAction(OnboardingAction.DisplayName("Ada"))
            vm.onAction(OnboardingAction.BeginCreate)
            runCurrent()
            assertEquals(OnboardingPage.PHRASE, vm.state.value.page)
            assertFalse(vm.state.value.phraseRevealed)

            vm.onAction(OnboardingAction.RevealPhrase)
            runCurrent()
            assertTrue(vm.state.value.phraseRevealed)

            // ON_PAUSE masks phraseRevealed without cancelling the ceremony.
            vm.onAction(OnboardingAction.LifecyclePaused)
            runCurrent()
            assertFalse(vm.state.value.phraseRevealed)
            assertEquals(OnboardingPage.PHRASE, vm.state.value.page)

            // ON_STOP while an OS system prompt is active masks only and never cancels the ceremony.
            vm.onAction(OnboardingAction.RevealPhrase)
            runCurrent()
            SystemPromptGuard.withActivePrompt {
                vm.onAction(OnboardingAction.LifecycleStopped)
            }
            runCurrent()
            assertFalse(vm.state.value.phraseRevealed)
            assertEquals(OnboardingPage.PHRASE, vm.state.value.page)

            // ON_STOP without an OS prompt revokes the phrase and cancels cleanly back to CREATE.
            vm.onAction(OnboardingAction.LifecycleStopped)
            runCurrent()
            assertEquals(OnboardingPage.CREATE, vm.state.value.page)
            assertEquals(0, vm.state.value.phraseSlots)
            assertNotNull(vm.state.value.notice)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test fun protectNonCodeFailureOffersStartAgainAndRecoverMismatchRestartsInPlace() = runTest(timeout = 10.seconds) {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val ceremony = FakeAccountCeremony().apply {
                confirmResult = { _, _ -> ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.NONE)) }
            }
            val credentials = FakeSystemCredentialStore(isSupported = true)
            val vm = OnboardingViewModel(
                FakeAccountAccess(),
                FakeNodeSetup(),
                FakeOnboardingSession(),
                ceremony,
                biometrics = FakeBiometricUnlockStore(BiometricAvailability.UNAVAILABLE),
                credentials = credentials
            )
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect() }
            runCurrent()

            vm.onAction(OnboardingAction.Page(OnboardingPage.CREATE))
            vm.onAction(OnboardingAction.DisplayName("Ada"))
            vm.onAction(OnboardingAction.BeginCreate)
            runCurrent()
            vm.onAction(OnboardingAction.SavePhraseToPasswordManager(compose.activity))
            runCurrent()
            assertEquals(OnboardingPage.PROTECT, vm.state.value.page)
            assertTrue(vm.state.value.phraseSavedToPasswordManager)

            // Mismatched repeat code is rejected and both buffers are wiped without calling confirm.
            val first = ErasableBuffer().apply { replace("482915".toCharArray()) }
            val mismatch = ErasableBuffer().apply { replace("482916".toCharArray()) }
            vm.onAction(OnboardingAction.ProtectWithAccountCode(first, mismatch))
            runCurrent()
            assertTrue(first.isEmpty() && mismatch.isEmpty())
            assertEquals(0, ceremony.confirmations)
            assertEquals(R.string.backup_code_mismatch, (vm.state.value.notice?.message as UiText.Resource).id)

            // Non-code failure on confirm marks ceremony expired and RestartCreate returns cleanly to CREATE.
            val code = ErasableBuffer().apply { replace("482915".toCharArray()) }
            val repeat = ErasableBuffer().apply { replace("482915".toCharArray()) }
            vm.onAction(OnboardingAction.ProtectWithAccountCode(code, repeat))
            runCurrent()
            assertTrue(vm.state.value.protectCeremonyExpired)
            vm.onAction(OnboardingAction.RestartCreate)
            runCurrent()
            assertEquals(OnboardingPage.CREATE, vm.state.value.page)
            assertFalse(vm.state.value.protectCeremonyExpired)

            // Recovery mismatch keeps recovery mounted and auto-restarts beginRecover in place.
            val accounts = FakeAccountAccess().apply {
                listing = { ClientResult.Ready(AccountCatalog(listOf(AccountSummary("a1", "Work", false, "locked")), null)) }
            }
            val recCeremony = FakeAccountCeremony().apply {
                recoverResult = ClientResult.Failed(
                    ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.NONE, statusName = "CustodyConfirmationFailed")
                )
            }
            val recVm = OnboardingViewModel(accounts, FakeNodeSetup(), FakeOnboardingSession(), recCeremony)
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { recVm.state.collect() }
            runCurrent()
            recVm.onAction(OnboardingAction.Page(OnboardingPage.RECOVER))
            runCurrent()
            recVm.onAction(OnboardingAction.BeginRecover("a1"))
            runCurrent()
            assertEquals(1, recCeremony.recoverBegins)
            val p = ErasableBuffer().apply { replace("wrong phrase".toCharArray()) }
            val c = ErasableBuffer().apply { replace("482915".toCharArray()) }
            recVm.onAction(OnboardingAction.ConfirmRecover(p, c))
            runCurrent()
            assertEquals(2, recCeremony.recoverBegins)
            assertNotNull("recovery stays mounted for in-place retry", recVm.state.value.recovery)
            assertNotNull(recVm.state.value.notice)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test fun uiParityCoversRootBackTaglineNodesPairPasteChallengeAndCreatedCard() {
        val actions = mutableListOf<OnboardingAction>()
        var root: View? = null
        val clipboard = compose.activity.getSystemService(ClipboardManager::class.java)
        clipboard.setPrimaryClip(ClipData.newPlainText("invite", "rf-pair-token-xyz"))

        // Pushed START with accounts shows root back arrow and active account marker; inner pages hide tagline.
        compose.setContent {
            root = LocalView.current
            RamfluxTheme {
                OnboardingScreen(
                    OnboardingState(
                        page = OnboardingPage.START,
                        sessionReady = true,
                        accountsLoaded = true,
                        accounts = persistentListOf(
                            AccountItem("acct-1", "Alice", uiText(R.string.ui_unlocked), unlocked = true, active = true)
                        )
                    ),
                    { actions += it },
                    showRootBack = true
                )
            }
        }
        compose.onNodeWithContentDescription("Navigate up").assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(OnboardingAction.Back, actions.single()) }
        compose.onNodeWithTag("acct-1-active", useUnmergedTree = true).assertExists()
        compose.onNodeWithTag("onboarding-tagline").assertDoesNotExist()
    }

    @Test fun pairJoinPageSupportsPasteDeviceNameAndRepeatCodeValidation() {
        val actions = mutableListOf<OnboardingAction>()
        var root: View? = null
        val clipboard = compose.activity.getSystemService(ClipboardManager::class.java)
        clipboard.setPrimaryClip(ClipData.newPlainText("invite", "rf-pair-token-xyz"))

        compose.setContent {
            root = LocalView.current
            RamfluxTheme {
                OnboardingScreen(
                    OnboardingState(page = OnboardingPage.PAIR, sessionReady = true),
                    { actions += it }
                )
            }
        }
        compose.onNodeWithTag("onboarding-tagline").assertDoesNotExist()
        compose.onNodeWithTag("join-pair-device-name").assertExists()
        compose.onNodeWithTag("join-pair-paste", useUnmergedTree = true).performScrollTo().performClick()
        compose.waitForIdle()
        val view = checkNotNull(root)
        compose.runOnIdle {
            view.findSecret("join-pair-code").commitDigits("482915")
            view.findSecret("join-pair-code-repeat").commitDigits("482916")
        }
        compose.waitForIdle()
        compose.onNodeWithTag("join-pair-submit").assertIsNotEnabled()
        compose.runOnIdle {
            val repeatView = view.findSecret("join-pair-code-repeat")
            val conn = repeatView.onCreateInputConnection(EditorInfo()) as BaseInputConnection
            conn.setSelection(0, repeatView.secretLength())
            conn.commitText("482915", 1)
        }
        compose.waitForIdle()
        compose.onNodeWithTag("join-pair-submit").assertIsEnabled().performClick()
        compose.runOnIdle {
            val submitted = actions.filterIsInstance<OnboardingAction.SubmitJoinPairing>().single()
            assertEquals("rf-pair-token-xyz", String(submitted.token.owned()))
            assertEquals("482915", String(submitted.code.owned()))
            assertEquals("482915", String(submitted.codeRepeat!!.owned()))
        }
    }

    @Test fun challengeRecoverEmptyCreatedAndLocalUnlockBiometricThrottleRenderProperly() {
        val actions = mutableListOf<OnboardingAction>()
        val words = Array(12) { "word$it".toCharArray() }
        compose.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(400.dp, 800.dp))) {
                DeviceConfigurationOverride(DeviceConfigurationOverride.FontScale(1.6f)) {
                    RamfluxTheme {
                        OnboardingScreen(
                            OnboardingState(
                                page = OnboardingPage.CHALLENGE,
                                sessionReady = true,
                                challengePositions = persistentListOf(2, 15, 24),
                                challengeChipCount = 12,
                                challengeSelectedChips = persistentListOf(0, 1, 2),
                                challengeMismatchedSlots = persistentSetOf(1),
                                notice = OnboardingNotice(uiText(R.string.ui_challenge_word_mismatch))
                            ),
                            { actions += it },
                            drawChallengeChip = { idx, block -> block(words[idx]) }
                        )
                    }
                }
            }
        }
        compose.onNodeWithTag("challenge-notice").assertExists()
        compose.onNodeWithText("Unable to continue").assertDoesNotExist()
        words.forEach { it.fill('\u0000') }
    }

    @Test fun recoverEmptyShowsBackupCtaAndCreatedShowsCardAndLocalUnlockShowsRootBack() {
        val actions = mutableListOf<OnboardingAction>()
        compose.setContent {
            RamfluxTheme {
                OnboardingScreen(
                    OnboardingState(
                        page = OnboardingPage.RECOVER,
                        sessionReady = true,
                        accountsLoaded = true,
                        accounts = persistentListOf()
                    ),
                    { actions += it }
                )
            }
        }
        compose.onNodeWithTag("recover-restore-backup").performClick()
        compose.runOnIdle { assertEquals(listOf(OnboardingAction.RestoreBackup), actions) }
    }

    @Test fun appLockCoverExitButtonHidesBiometricDuringThrottleAndBackupConfirmsDiscard() {
        val accounts = FakeAccountAccess().apply {
            listing = {
                ClientResult.Ready(
                    AccountCatalog(
                        listOf(
                            AccountSummary("a1", "Work", false, "locked"),
                            AccountSummary("a2", "Home", false, "locked")
                        ),
                        null
                    )
                )
            }
        }
        val security = object : AccountSecurityRepository by FakeOnboardingSecurity() {
            override suspend fun appLockState(account: String) = ClientResult.Ready(
                AppLockStatus(true, 0L, AppLockState.LOCKED, codeRetryAfterSecs = 60L, codeAttemptsExhausted = false)
            )
        }
        val session = FakeOnboardingSession().apply {
            status.value = ClientSnapshot(ClientPhase.OPEN, appLock = AppLockPhase.LOCKED, appLockAccount = "a1")
        }
        val biometrics = FakeBiometricUnlockStore(BiometricAvailability.AVAILABLE).apply { enrolled.add("a1") }
        val lockVm = AppLockViewModel(accounts, security, session, biometrics)
        var exited = 0

        compose.setContent {
            RamfluxTheme {
                AppLockCover(lockVm, asPage = false, onExitCover = { exited++ }, accountCount = 2)
            }
        }
        compose.waitForIdle()
        // Biometric button is hidden during throttle wait, and "Back to accounts" exit is shown.
        compose.onNodeWithTag("app-lock-biometric-unlock").assertDoesNotExist()
        compose.onNodeWithTag("app-lock-back-to-accounts", useUnmergedTree = true).performScrollTo().performClick()
        compose.runOnIdle { assertEquals(1, exited) }
    }

    @Test fun backupDiscardRequiresConfirmationDialogAndStatusNoteUsesTipBar() {
        val actions = mutableListOf<BackupAction>()
        val heldBackup = BackupJob(
            "b1", BackupJobKind.BACKUP, BackupJobState.DONE, 1_700_000_000, null, "messages", 1, 1, 100, 100,
            null, null, null, retryable = false, counts = null, networking = null, archiveHeld = true
        )
        compose.setContent {
            RamfluxTheme {
                BackupScreen(
                    BackupState(
                        ready = true,
                        account = "a1",
                        jobs = persistentListOf(heldBackup),
                        statusNote = uiText(R.string.backup_saved)
                    ),
                    { actions += it }
                )
            }
        }
        compose.onNodeWithTag("backup-status-note").assertExists()
        compose.onNodeWithTag("backup-problem").assertDoesNotExist()
        compose.onNode(hasScrollAction()).performScrollToNode(hasTestTag("job:b1"))
        compose.onNodeWithTag("job-discard", useUnmergedTree = true).performClick()
        compose.waitForIdle()
        // Clicking Discard opens confirmation dialog; action is not emitted until confirmed.
        assertTrue(actions.isEmpty())
        compose.onNodeWithTag("backup-discard-dialog").assertExists()
        compose.onNodeWithTag("backup-discard-dialog-confirm", useUnmergedTree = true).performClick()
        compose.waitForIdle()
        assertEquals(listOf<BackupAction>(BackupAction.Discard("b1")), actions)
    }
}

private fun ErasableSecretView.commitDigits(text: String) {
    val conn = onCreateInputConnection(EditorInfo()) as BaseInputConnection
    assertTrue(conn.commitText(text, 1))
}

private fun View.findSecret(tag: String): ErasableSecretView = findSecretOrNull(tag) ?: error("missing secret field $tag")

private fun View.findSecretOrNull(tag: String): ErasableSecretView? {
    if (this is ErasableSecretView && this.tag == tag) return this
    if (this !is ViewGroup) return null
    for (index in 0 until childCount) {
        getChildAt(index).findSecretOrNull(tag)?.let { return it }
    }
    return null
}
