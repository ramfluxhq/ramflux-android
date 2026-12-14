// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.onboarding

import android.app.Application
import android.content.ComponentName
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.fragment.app.FragmentActivity
import androidx.test.core.app.ApplicationProvider
import kotlin.time.Duration.Companion.seconds
import kotlinx.collections.immutable.persistentListOf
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.rules.TestWatcher
import org.junit.runner.Description
import org.junit.runner.RunWith
import org.ramflux.data.AccountCatalog
import org.ramflux.data.AccountSummary
import org.ramflux.data.AppLockPhase
import org.ramflux.data.BiometricAvailability
import org.ramflux.data.BiometricPrepareResult
import org.ramflux.data.BiometricPromptCopy
import org.ramflux.data.BiometricUnsealResult
import org.ramflux.data.ClientFailureKind
import org.ramflux.data.ClientOutcome
import org.ramflux.data.ClientPhase
import org.ramflux.data.ClientProblem
import org.ramflux.data.ClientResult
import org.ramflux.data.ClientSnapshot
import org.ramflux.data.CredentialLoadResult
import org.ramflux.data.CredentialSaveResult
import org.ramflux.data.SavedNode
import org.ramflux.designsystem.RamfluxTheme
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class OnboardingUxPolishTest {
    private val compose = createAndroidComposeRule<FragmentActivity>()

    @get:Rule
    val rules: RuleChain = RuleChain.outerRule(object : TestWatcher() {
        override fun starting(description: Description) {
            val app = ApplicationProvider.getApplicationContext<Application>()
            Shadows.shadowOf(app.packageManager).addActivityIfNotPresent(ComponentName(app, FragmentActivity::class.java))
        }
    }).around(compose)

    private fun testPromptCopy() = BiometricPromptCopy("Protect", "Confirm", "Use code")

    @Test fun shuffledChipChallengePreValidatesAndZeroizesBeforeProtectStep() = runTest(timeout = 10.seconds) {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val ceremony = FakeAccountCeremony()
            val biometrics = FakeBiometricUnlockStore(BiometricAvailability.AVAILABLE)
            val credentials = FakeSystemCredentialStore(isSupported = true)
            val vm = OnboardingViewModel(
                FakeAccountAccess(),
                FakeNodeSetup(),
                FakeOnboardingSession(),
                ceremony,
                biometrics = biometrics,
                credentials = credentials
            )
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect() }
            runCurrent()

            vm.onAction(OnboardingAction.Page(OnboardingPage.CREATE))
            vm.onAction(OnboardingAction.DisplayName("Ada"))
            vm.onAction(OnboardingAction.BeginCreate)
            runCurrent()
            assertEquals(OnboardingPage.PHRASE, vm.state.value.page)
            assertTrue(vm.state.value.credentialStoreAvailable)

            vm.onAction(OnboardingAction.PhraseSaved)
            runCurrent()
            assertEquals(OnboardingPage.CHALLENGE, vm.state.value.page)
            assertEquals(12, vm.state.value.challengeChipCount)
            assertEquals(listOf(null, null, null), vm.state.value.challengeSelectedChips)
            assertFalse("No secret word leaks into state", vm.state.value.toString().contains("alpha"))

            // Read the 12 chip labels through the Canvas borrowing API to find targets and decoys.
            val chipWords = (0 until 12).map { index ->
                var value = ""
                vm.drawChallengeChip(index) { chars -> value = String(chars) }
                value
            }
            assertEquals(12, chipWords.toSet().size)
            val target0 = chipWords.indexOf("alpha1")
            val target1 = chipWords.indexOf("alpha14")
            val target2 = chipWords.indexOf("alpha23")
            assertTrue(target0 >= 0 && target1 >= 0 && target2 >= 0)
            val decoy = (0 until 12).first { it != target0 && it != target1 && it != target2 }

            // Select one wrong word: pre-submit guard must highlight the wrong slot without calling Core confirm!
            vm.onAction(OnboardingAction.SelectChallengeChip(target0))
            vm.onAction(OnboardingAction.SelectChallengeChip(decoy))
            vm.onAction(OnboardingAction.SelectChallengeChip(target2))
            vm.onAction(OnboardingAction.VerifyChallengeWords)
            runCurrent()
            assertEquals(OnboardingPage.CHALLENGE, vm.state.value.page)
            assertEquals(setOf(1), vm.state.value.challengeMismatchedSlots)
            assertEquals(0, ceremony.confirmations)
            assertNotNull(vm.state.value.notice)

            // Clear slot 1, pick the right chip, verify -> advances to PROTECT and erases the chip pool!
            vm.onAction(OnboardingAction.ClearChallengeSlot(1))
            vm.onAction(OnboardingAction.SelectChallengeChip(target1))
            vm.onAction(OnboardingAction.VerifyChallengeWords)
            runCurrent()
            assertEquals(OnboardingPage.PROTECT, vm.state.value.page)
            assertEquals(0, vm.state.value.challengeChipCount)
            var drewAfterVerify = false
            vm.drawChallengeChip(0) { drewAfterVerify = true }
            assertFalse(drewAfterVerify)

            // Complete with Route A Biometrics -> commits seal under new accountId and reaches CREATED!
            var confirmedWords: List<String> = emptyList()
            var confirmedCode = ""
            ceremony.confirmResult = { words, code ->
                confirmedWords = words.map { String(it) }
                confirmedCode = String(code)
                ClientResult.Ready("account-bio-1")
            }
            vm.onAction(OnboardingAction.ProtectWithBiometrics(compose.activity, testPromptCopy()))
            runCurrent()
            assertEquals(OnboardingPage.CREATED, vm.state.value.page)
            assertEquals("account-bio-1", vm.state.value.createdAccountId)
            assertEquals(listOf("alpha1", "alpha14", "alpha23"), confirmedWords)
            assertEquals("482915", confirmedCode)
            assertEquals("account-bio-1", biometrics.lastSeal?.committedAccountId)
            assertFalse(biometrics.lastSeal?.closed ?: true)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test fun routeBPasswordManagerSaveAutoChallengesAndAdvancesToProtect() = runTest(timeout = 10.seconds) {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val ceremony = FakeAccountCeremony()
            val nodes = FakeNodeSetup().apply {
                listing = ClientResult.Ready(listOf(SavedNode("n1", "https://vd2-rf.sylvode.org:8443", "k", true, false, true)))
            }
            val biometrics = FakeBiometricUnlockStore(BiometricAvailability.UNAVAILABLE)
            val credentials = FakeSystemCredentialStore(isSupported = true)
            val vm = OnboardingViewModel(
                FakeAccountAccess(),
                nodes,
                FakeOnboardingSession(),
                ceremony,
                biometrics = biometrics,
                credentials = credentials
            )
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect() }
            runCurrent()

            vm.onAction(OnboardingAction.Page(OnboardingPage.CREATE))
            vm.onAction(OnboardingAction.DisplayName("Ada"))
            vm.onAction(OnboardingAction.BeginCreate)
            runCurrent()
            assertEquals(OnboardingPage.PHRASE, vm.state.value.page)

            vm.onAction(OnboardingAction.SavePhraseToPasswordManager(compose.activity))
            runCurrent()
            assertEquals("ramflux:Ada@vd2-rf.sylvode.org", credentials.lastSavedId)
            assertEquals((0 until 24).joinToString(" ") { "alpha$it" }, credentials.lastSavedPhrase)
            assertEquals(OnboardingPage.PROTECT, vm.state.value.page)
            assertFalse(vm.state.value.biometricAvailable)

            // Manual 6-digit code completes creation using the auto-extracted target words.
            var submittedWords: List<String> = emptyList()
            ceremony.confirmResult = { words, _ ->
                submittedWords = words.map { String(it) }
                ClientResult.Ready("account-pm-1")
            }
            val code = ErasableBuffer().apply { replace("739204".toCharArray()) }
            vm.onAction(OnboardingAction.ProtectWithAccountCode(code))
            runCurrent()
            assertTrue(code.isEmpty())
            assertEquals(listOf("alpha1", "alpha14", "alpha23"), submittedWords)
            assertEquals(OnboardingPage.CREATED, vm.state.value.page)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test fun biometricProtectFailureClosesPendingSealWithoutOrphaningKey() = runTest(timeout = 10.seconds) {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val ceremony = FakeAccountCeremony().apply {
                confirmResult = { _, _ ->
                    ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.NONE))
                }
            }
            val biometrics = FakeBiometricUnlockStore(BiometricAvailability.AVAILABLE)
            val credentials = FakeSystemCredentialStore(isSupported = true)
            val vm = OnboardingViewModel(
                FakeAccountAccess(),
                FakeNodeSetup(),
                FakeOnboardingSession(),
                ceremony,
                biometrics = biometrics,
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

            // Cancelled biometric prompt keeps ceremony intact without calling confirm.
            biometrics.prepareResult = { BiometricPrepareResult.Cancelled }
            vm.onAction(OnboardingAction.ProtectWithBiometrics(compose.activity, testPromptCopy()))
            runCurrent()
            assertEquals(0, ceremony.confirmations)
            assertEquals(OnboardingPage.PROTECT, vm.state.value.page)

            // Failed Core confirm closes the pending seal so no orphaned key remains.
            biometrics.prepareResult = null
            vm.onAction(OnboardingAction.ProtectWithBiometrics(compose.activity, testPromptCopy()))
            runCurrent()
            assertEquals(1, ceremony.confirmations)
            assertNull(biometrics.lastSeal?.committedAccountId)
            assertTrue(biometrics.lastSeal?.closed == true)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test fun biometricUnlockWorksOnAppLockCoverAndHandlesInvalidation() = runTest(timeout = 10.seconds) {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val accounts = FakeAccountAccess()
            val session = FakeOnboardingSession().apply {
                status.value = ClientSnapshot(ClientPhase.OPEN, appLock = AppLockPhase.LOCKED, appLockAccount = "acc-1")
            }
            val biometrics = FakeBiometricUnlockStore(BiometricAvailability.AVAILABLE).apply {
                enrolled.add("acc-1")
            }
            val vm = AppLockViewModel(accounts, FakeOnboardingSecurity(), session, biometrics)
            runCurrent()
            assertTrue(vm.state.value.biometricAvailable)

            // Invalidated key turns off biometricAvailable and shows a notice.
            biometrics.unsealResult = { BiometricUnsealResult.Invalidated }
            vm.unlockWithBiometrics(compose.activity, testPromptCopy())
            runCurrent()
            assertFalse(vm.state.value.biometricAvailable)
            assertNotNull(vm.state.value.notice)
            assertEquals(0, accounts.unlocks)

            // Valid unseal unlocks via accounts.unlock.
            biometrics.unsealResult = null
            vm.unlockWithBiometrics(compose.activity, testPromptCopy())
            runCurrent()
            assertEquals(1, accounts.unlocks)
            assertEquals("acc-1", accounts.lastUnlockId)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test fun routeBFillFromSavedPasswordsPopulatesRecoveryBufferAndDegradesOnUnavailable() = runTest(timeout = 10.seconds) {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val accounts = FakeAccountAccess().apply {
                listing = { ClientResult.Ready(AccountCatalog(listOf(AccountSummary("acc-1", "Work", false, "locked")), null)) }
            }
            val ceremony = FakeAccountCeremony()
            val credentials = FakeSystemCredentialStore(isSupported = true).apply {
                loadResult = { CredentialLoadResult.Loaded("one two three".toCharArray()) }
            }
            val vm = OnboardingViewModel(
                accounts,
                FakeNodeSetup(),
                FakeOnboardingSession(),
                ceremony,
                credentials = credentials
            )
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect() }
            runCurrent()

            vm.onAction(OnboardingAction.Page(OnboardingPage.RECOVER))
            runCurrent()
            vm.onAction(OnboardingAction.BeginRecover("acc-1"))
            runCurrent()
            assertEquals(OnboardingPage.RECOVER, vm.state.value.page)

            val buffer = ErasableBuffer()
            vm.onAction(OnboardingAction.FillRecoveryFromPasswordManager(compose.activity, buffer))
            runCurrent()
            assertEquals("one two three", String(buffer.owned()))
            buffer.clear()

            // Unavailable degrades gracefully.
            credentials.saveResult = CredentialSaveResult.Unavailable
            credentials.loadResult = { CredentialLoadResult.Unavailable }
            vm.onAction(OnboardingAction.FillRecoveryFromPasswordManager(compose.activity, buffer))
            runCurrent()
            assertFalse(vm.state.value.credentialStoreAvailable)
            assertNotNull(vm.state.value.notice)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test fun phraseVeilChallengeChipsAndProtectStepRenderAndInteractCleanly() {
        val actions = mutableListOf<OnboardingAction>()
        val words = Array(24) { "word$it".toCharArray() }
        var state by mutableStateOf(
            OnboardingState(
                page = OnboardingPage.PHRASE,
                sessionReady = true,
                phraseSlots = 24,
                credentialStoreAvailable = true
            )
        )
        compose.setContent {
            RamfluxTheme {
                OnboardingScreen(
                    state,
                    { actions.add(it) },
                    drawPhrase = { index, block -> block(words[index]) },
                    drawChallengeChip = { index, block -> block(words[index]) }
                )
            }
        }
        // Phrase page starts behind privacy veil (in-place replacement, no grid underneath), with both Route B and manual actions.
        compose.onNodeWithTag("phrase-privacy-veil").assertIsDisplayed()
        compose.onNodeWithTag("recovery-phrase").assertDoesNotExist()
        compose.onNodeWithTag("phrase-save-password-manager").assertIsDisplayed().assertIsEnabled()
        compose.onNodeWithTag("phrase-saved").assertIsDisplayed().assertIsEnabled()
        compose.onNodeWithTag("phrase-reveal-toggle").performScrollTo().performClick()
        compose.runOnIdle {
            assertTrue(actions.contains(OnboardingAction.RevealPhrase))
            state = state.copy(phraseRevealed = true)
        }
        compose.onNodeWithTag("phrase-privacy-veil").assertDoesNotExist()
        compose.onNodeWithTag("recovery-phrase").assertExists()
        compose.onNodeWithText("01").performScrollTo().assertExists()

        // Switch to imToken-style CHALLENGE page.
        state = OnboardingState(
            page = OnboardingPage.CHALLENGE,
            sessionReady = true,
            challengePositions = persistentListOf(2, 15, 24),
            challengeChipCount = 12,
            challengeSelectedChips = persistentListOf(null, null, null)
        )
        compose.onNodeWithTag("challenge-slot-0").assertExists()
        compose.onNodeWithTag("challenge-slot-1").assertExists()
        compose.onNodeWithTag("challenge-slot-2").assertExists()
        compose.onNodeWithTag("verify-challenge").assertIsNotEnabled()
        compose.onNodeWithTag("challenge-chip-0").performScrollTo().performClick()
        compose.runOnIdle { assertTrue(actions.contains(OnboardingAction.SelectChallengeChip(0))) }

        // Switch to PROTECT page with biometrics primary and 6-digit code fallback (with repeat confirmation).
        state = OnboardingState(
            page = OnboardingPage.PROTECT,
            sessionReady = true,
            biometricAvailable = true,
            phraseSavedToPasswordManager = true
        )
        compose.onNodeWithTag("protect-password-manager-saved").assertIsDisplayed()
        compose.onNodeWithTag("protect-biometrics-card").assertIsDisplayed()
        compose.onNodeWithTag("protect-biometrics").assertIsDisplayed().assertIsEnabled()
        compose.onNodeWithTag("protect-use-code").assertIsDisplayed().performClick()
        compose.onNodeWithTag("account-code").assertExists()
        compose.onNodeWithTag("account-code-repeat").assertExists()
        compose.onNodeWithTag("protect-use-biometrics").assertIsDisplayed()
        words.forEach { it.fill('\u0000') }
    }

    @Test fun confirmShowsEncryptingKeyProgressAndSurvivesTransientSuspend() = runTest(timeout = 10.seconds) {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val gate = kotlinx.coroutines.CompletableDeferred<ClientResult<String>>()
            val ceremony = FakeAccountCeremony().apply {
                confirmResult = { _, _ -> gate.await() }
            }
            val session = object : FakeOnboardingSession() {
                var resumed = 0
                override suspend fun foreground() {
                    resumed++
                    status.value = status.value.copy(suspended = false)
                }
            }
            val biometrics = FakeBiometricUnlockStore(BiometricAvailability.AVAILABLE).apply {
                prepareResult = {
                    // Simulate transient OS suspend while BiometricPrompt / CredentialManager was open.
                    session.status.value = session.status.value.copy(suspended = true)
                    val seal = FakePendingBiometricSeal().also { lastSeal = it }
                    BiometricPrepareResult.Ready("482915".toCharArray(), seal)
                }
            }
            val credentials = FakeSystemCredentialStore(isSupported = true)
            val vm = OnboardingViewModel(
                FakeAccountAccess(),
                FakeNodeSetup(),
                session,
                ceremony,
                biometrics = biometrics,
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

            vm.onAction(OnboardingAction.ProtectWithBiometrics(compose.activity, testPromptCopy()))
            runCurrent()
            assertEquals(1, session.resumed)
            assertTrue(vm.state.value.busy)
            val busyMsg = vm.state.value.busyMessage as? org.ramflux.designsystem.UiText.Resource
            assertEquals(org.ramflux.feature.onboarding.impl.R.string.ui_encrypting_account_key, busyMsg?.id)

            gate.complete(ClientResult.Ready("account-resumed-1"))
            runCurrent()
            assertFalse(vm.state.value.busy)
            assertNull(vm.state.value.busyMessage)
            assertEquals(OnboardingPage.CREATED, vm.state.value.page)
            assertEquals("account-resumed-1", biometrics.lastSeal?.committedAccountId)
        } finally {
            Dispatchers.resetMain()
        }
    }
}
