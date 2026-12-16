// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.settings

import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestWatcher
import org.junit.runner.Description
import org.ramflux.data.*
import org.ramflux.sdk.SecretBytes

@OptIn(ExperimentalCoroutinesApi::class)
class SettingsSecurityTest {
    @get:Rule val main = object : TestWatcher() {
        override fun starting(description: Description) = Dispatchers.setMain(StandardTestDispatcher())
        override fun finished(description: Description) = Dispatchers.resetMain()
    }
    private fun TestScope.open(security: AccountSecurityRepository): SettingsViewModel {
        val vm = SettingsViewModel(
            FakeSettingsAccounts(),
            FakeDeviceDirectory(),
            FakeAccountStatus(),
            FakeSettingsAppearance(),
            FakeSettingsSession(),
            FakeSettingsLanguage(),
            security
        )
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect() }
        runCurrent()
        return vm
    }
    private fun state(phase: PairingPhase, emoji: List<Int>? = null, proposal: String? = null, result: String? = null) = PairingState(
        "op", 2u, phase, 2_000_000_000, if (phase == PairingPhase.INVITED) null else "th", emoji,
        if (phase == PairingPhase.INVITED) null else "laptop", if (phase == PairingPhase.INVITED) null else "Laptop",
        listOf("message", "sync"), 1_900_000_000, proposal, result
    )

    @Test fun invitationIsDrawnFromErasableCharsThenCompareReviewAndConfirmedApproval() = runTest(timeout = 5.seconds) {
        val token = "{\"schema\":\"ramflux.pairing.InviteToken.v2\",\"recipient_token\":\"secret\"}".toByteArray()
        val security = FakeAccountSecurity().apply {
            begin = ClientResult.Ready(PairingInvitation("op", 2u, 2_000_000_000, SecretBytes.take(token)))
            statuses += ClientResult.Ready(state(PairingPhase.INVITED))
        }
        val vm = open(security)
        vm.onAction(SettingsAction.Page(SettingsPage.DEVICES))
        vm.onAction(SettingsAction.Page(SettingsPage.PAIRING))
        vm.onAction(SettingsAction.StartPairing)
        runCurrent()
        assertTrue(token.all { it == 0.toByte() })
        val pairing = vm.state.value.pairing
        assertEquals(PairingStep.INVITED, pairing.step)
        assertFalse(pairing.toString().contains("secret"))
        val drawn = StringBuilder()
        repeat(pairing.invitationChunks) { index -> vm.drawInvitation(index) { drawn.append(it) } }
        assertTrue(drawn.contains("secret"))
        assertTrue("the invitation is also encoded as a QR code", pairing.invitationModules > 0)
        var lent = 0
        vm.drawInvitationQr { dark -> if (dark(0, 0)) lent++ }
        assertEquals("the finder pattern's corner module is dark", 1, lent)
        vm.onAction(SettingsAction.InvitationAsText(true))
        runCurrent()
        assertTrue(vm.state.value.pairing.invitationAsText)

        security.statuses += ClientResult.Ready(state(PairingPhase.SAS_PENDING, emoji = listOf(0, 1, 2, 3, 4, 5, 63)))
        advanceTimeBy(2_100)
        runCurrent()
        assertEquals(PairingStep.COMPARE, vm.state.value.pairing.step)
        assertEquals(0, vm.state.value.pairing.invitationChunks)
        assertEquals(0, vm.state.value.pairing.invitationModules)
        vm.drawInvitationQr { lent = -1 }
        assertEquals("the QR modules are erased with the invitation", 1, lent)
        var after = StringBuilder()
        vm.drawInvitation(0) { after.append(it) }
        assertTrue("the invitation is erased once the joining device used it", after.isEmpty())

        security.step = ClientResult.Ready(state(PairingPhase.PROPOSAL_PENDING, proposal = "ph"))
        vm.onAction(SettingsAction.ComparePairing(true))
        runCurrent()
        assertEquals(PairingStep.REVIEW, vm.state.value.pairing.step)
        assertEquals("Laptop", vm.state.value.pairing.peerName)
        vm.onAction(SettingsAction.ApprovePairing)
        runCurrent()
        assertFalse("approval waits for the host confirmation", security.calls.any { it.startsWith("approve") })
        assertTrue(vm.state.value.pairing.confirmApprove)
        security.step = ClientResult.Ready(state(PairingPhase.COMPLETED, result = "Completed"))
        vm.onAction(SettingsAction.ConfirmApprovePairing)
        runCurrent()
        assertEquals("approve:true", security.calls.last { it.startsWith("approve") })
        assertEquals(PairingEnd.COMPLETED, vm.state.value.pairing.ended)
        assertEquals(PairingStep.ENDED, vm.state.value.pairing.step)
    }

    @Test fun leavingAnOpenInvitationCancelsItAtTheSdkAndRefusalsEndTyped() = runTest(timeout = 5.seconds) {
        val security = FakeAccountSecurity().apply {
            begin = ClientResult.Ready(PairingInvitation("op", 2u, 2_000_000_000, SecretBytes.take("{}".toByteArray())))
        }
        val vm = open(security)
        vm.onAction(SettingsAction.Page(SettingsPage.PAIRING))
        vm.onAction(SettingsAction.StartPairing)
        runCurrent()
        vm.onAction(SettingsAction.Back)
        runCurrent()
        assertEquals("cancel:op", security.calls.last())
        assertEquals(SettingsPage.DEVICES, vm.state.value.page)
        assertEquals(PairingStep.IDLE, vm.state.value.pairing.step)

        security.begin = ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.REFUSED, statusName = "NotFound"))
        vm.onAction(SettingsAction.Page(SettingsPage.PAIRING))
        vm.onAction(SettingsAction.StartPairing)
        runCurrent()
        assertEquals(PairingEnd.FAILED, vm.state.value.pairing.ended)
        assertEquals("NotFound", vm.state.value.pairing.result)
    }

    @Test fun requestPolicyReadsAndWritesAndCodeChangeKeepsDigitsOutOfState() = runTest(timeout = 5.seconds) {
        val security = FakeAccountSecurity()
        val vm = open(security)
        vm.onAction(SettingsAction.Page(SettingsPage.ACCOUNT))
        vm.onAction(SettingsAction.Page(SettingsPage.PRIVACY))
        runCurrent()
        assertEquals(ContactRequestPolicy.MANUAL, vm.state.value.privacy.policy)
        vm.onAction(SettingsAction.RequestPolicy(ContactRequestPolicy.AUTO_ACCEPT))
        runCurrent()
        assertEquals(ContactRequestPolicy.AUTO_ACCEPT, vm.state.value.privacy.policy)
        assertEquals("policy:auto_accept", security.calls.last())
        vm.onAction(SettingsAction.Back)
        runCurrent()
        assertEquals(SettingsPage.ACCOUNT, vm.state.value.page)

        vm.onAction(SettingsAction.OpenCodeChange)
        "258036".forEach { vm.onAction(SettingsAction.CodeDigit(false, it)) }
        "740399".forEach { vm.onAction(SettingsAction.CodeDigit(true, it)) }
        vm.onAction(SettingsAction.CodeDigit(true, null))
        vm.onAction(SettingsAction.CodeDigit(true, '5'))
        runCurrent()
        assertEquals(6, vm.state.value.codeChange.nextDigits)
        assertFalse(vm.state.value.toString().contains("258036"))
        "740395".forEach { vm.onAction(SettingsAction.RepeatDigit(it)) }
        vm.onAction(SettingsAction.SubmitCodeChange)
        runCurrent()
        assertEquals("258036" to "740395", security.codes.single())
        assertTrue(vm.state.value.codeChange.done)

        security.code = ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.NONE, statusName = "trivial_code"))
        vm.onAction(SettingsAction.OpenCodeChange)
        "258036".forEach { vm.onAction(SettingsAction.CodeDigit(false, it)) }
        "111111".forEach { vm.onAction(SettingsAction.CodeDigit(true, it)) }
        "111111".forEach { vm.onAction(SettingsAction.RepeatDigit(it)) }
        vm.onAction(SettingsAction.SubmitCodeChange)
        runCurrent()
        assertNotNull(vm.state.value.codeChange.problem)
        assertEquals(0, vm.state.value.codeChange.currentDigits)
    }

    @Test fun pairingBusyContinuesPollingAndFinishingHidesCancel() = runTest(timeout = 5.seconds) {
        val security = FakeAccountSecurity().apply {
            begin = ClientResult.Ready(PairingInvitation("op", 2u, 2_000_000_000, SecretBytes.take("{}".toByteArray())))
            statuses += ClientResult.Failed(
                ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.REFUSED, statusName = "Busy", retryAfterSecs = 1)
            )
            statuses += ClientResult.Ready(state(PairingPhase.PREPARED))
            statuses += ClientResult.Ready(state(PairingPhase.COMPLETED, result = "Completed"))
        }
        val vm = open(security)
        vm.onAction(SettingsAction.Page(SettingsPage.PAIRING))
        vm.onAction(SettingsAction.StartPairing)
        runCurrent()
        assertEquals(PairingStep.INVITED, vm.state.value.pairing.step)
        assertTrue(vm.state.value.pairing.canCancel)
        advanceTimeBy(2_100)
        runCurrent()
        assertEquals(PairingStep.WORKING, vm.state.value.pairing.step)
        assertFalse("finishing phase hides cancel", vm.state.value.pairing.canCancel)
        advanceTimeBy(2_100)
        runCurrent()
        assertEquals(PairingStep.ENDED, vm.state.value.pairing.step)
        assertEquals(PairingEnd.COMPLETED, vm.state.value.pairing.ended)
    }

    @Test fun pairingBusyRecoversPersistedOperationAndAllowsResumeOrCancel() = runTest(timeout = 5.seconds) {
        val store = MemoryPairingOperationStore()
        store.save("a", SavedPairingOperation("op-saved", 4u))
        val security = FakeAccountSecurity().apply {
            begin = ClientResult.Failed(
                ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.REFUSED, statusName = "Busy", retryAfterSecs = 1)
            )
            statuses += ClientResult.Ready(
                PairingState(
                    "op-saved", 4u, PairingPhase.SAS_PENDING, 2_000_000_000, "th",
                    listOf(0, 1, 2, 3, 4, 5), "laptop", "Laptop", listOf("message"), 1_900_000_000, null, null
                )
            )
            step = ClientResult.Ready(state(PairingPhase.CANCELLED).copy(operationId = "op-saved", generation = 4u))
        }
        val vm = SettingsViewModel(
            FakeSettingsAccounts(),
            FakeDeviceDirectory(),
            FakeAccountStatus(),
            FakeSettingsAppearance(),
            FakeSettingsSession(),
            FakeSettingsLanguage(),
            security,
            NoOpAvatarRepository,
            store
        )
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect() }
        runCurrent()
        vm.onAction(SettingsAction.Page(SettingsPage.PAIRING))
        runCurrent()
        assertEquals(PairingStep.COMPARE, vm.state.value.pairing.step)
        assertEquals("Laptop", vm.state.value.pairing.peerName)
        vm.onAction(SettingsAction.CancelPairing)
        runCurrent()
        assertEquals("cancel:op-saved", security.calls.last())
        assertNull("cancelled operation is cleared from store", store.load("a"))
    }

    @Test fun leavingFinalizingPairingDoesNotCancelAndResumesOnReopen() = runTest(timeout = 5.seconds) {
        val store = MemoryPairingOperationStore()
        val security = FakeAccountSecurity().apply {
            begin = ClientResult.Ready(PairingInvitation("op-fin", 2u, 2_000_000_000, SecretBytes.take("{}".toByteArray())))
            statuses += ClientResult.Ready(state(PairingPhase.PREPARED).copy(operationId = "op-fin"))
        }
        val vm = SettingsViewModel(
            FakeSettingsAccounts(),
            FakeDeviceDirectory(),
            FakeAccountStatus(),
            FakeSettingsAppearance(),
            FakeSettingsSession(),
            FakeSettingsLanguage(),
            security,
            NoOpAvatarRepository,
            store
        )
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect() }
        runCurrent()
        vm.onAction(SettingsAction.Page(SettingsPage.PAIRING))
        vm.onAction(SettingsAction.StartPairing)
        runCurrent()
        assertEquals(PairingStep.WORKING, vm.state.value.pairing.step)
        assertFalse(vm.state.value.pairing.canCancel)
        vm.onAction(SettingsAction.Back)
        runCurrent()
        assertFalse("finalizing pairing must not be cancelled on Back", security.calls.any { it.startsWith("cancel:") })
        assertNotNull("persisted operation stays stored when finalizing", store.load("a"))
    }

    private fun validDesktopRendezvousQr(): String {
        val k1 = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { 1 })
        val k2 = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { 2 })
        val k3 = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { 3 })
        val json = """{"exp":1765872000,"jpk":"$k3","nk":"$k1","o":"https://vd2-rf.sylvode.org:8443","rid":"$k2","v":2}"""
        return PairingRendezvousQr.PREFIX +
            java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(json.toByteArray(Charsets.UTF_8))
    }

    @Test fun scanningDesktopQrTransitionsDirectlyToSasAndApprove() = runTest(timeout = 5.seconds) {
        val qr = validDesktopRendezvousQr()
        val token = "{\"schema\":\"ramflux.pairing.InviteToken.v2\",\"recipient_token\":\"secret\"}".toByteArray()
        val security = FakeAccountSecurity().apply {
            begin = ClientResult.Ready(PairingInvitation("op-qr", 2u, 2_000_000_000, SecretBytes.take(token)))
            statuses += ClientResult.Ready(state(PairingPhase.INVITED).copy(operationId = "op-qr"))
            statuses += ClientResult.Ready(
                state(PairingPhase.SAS_PENDING, emoji = listOf(0, 1, 2, 3, 4, 5, 63)).copy(operationId = "op-qr")
            )
        }
        val vm = open(security)
        vm.onAction(SettingsAction.Page(SettingsPage.PAIRING))
        vm.onAction(SettingsAction.ScanPairingQr("  $qr  "))
        runCurrent()

        assertTrue("scanned rendezvous token bytes are erased immediately", token.all { it == 0.toByte() })
        assertEquals(listOf("begin:qr"), security.calls.filter { it.startsWith("begin") })
        assertEquals(listOf<String?>(qr), security.beginRendezvousQrs)
        // While waiting for Desktop to join (phase still INVITED), phone stays in WORKING instead of showing phone QR.
        assertEquals(PairingStep.WORKING, vm.state.value.pairing.step)
        assertEquals(0, vm.state.value.pairing.invitationChunks)
        assertEquals(0, vm.state.value.pairing.invitationModules)
        assertTrue(vm.state.value.pairing.canCancel)

        advanceTimeBy(2_100)
        runCurrent()
        assertEquals(PairingStep.COMPARE, vm.state.value.pairing.step)
        assertEquals(listOf(0, 1, 2, 3, 4, 5, 63), vm.state.value.pairing.emoji)

        security.step = ClientResult.Ready(state(PairingPhase.PROPOSAL_PENDING, proposal = "ph").copy(operationId = "op-qr"))
        vm.onAction(SettingsAction.ComparePairing(true))
        runCurrent()
        assertEquals(PairingStep.REVIEW, vm.state.value.pairing.step)

        vm.onAction(SettingsAction.ApprovePairing)
        security.step = ClientResult.Ready(state(PairingPhase.COMPLETED, result = "Completed").copy(operationId = "op-qr"))
        vm.onAction(SettingsAction.ConfirmApprovePairing)
        runCurrent()
        assertEquals(PairingStep.ENDED, vm.state.value.pairing.step)
        assertEquals(PairingEnd.COMPLETED, vm.state.value.pairing.ended)

        vm.onAction(SettingsAction.RestartPairingScan)
        runCurrent()
        assertEquals(PairingStep.IDLE, vm.state.value.pairing.step)
        assertEquals(1, vm.state.value.pairing.scanAttempt)
    }

    @Test fun duplicateScanCallbacksWhileInFlightAreIgnored() = runTest(timeout = 5.seconds) {
        val qr = validDesktopRendezvousQr()
        val gate = CompletableDeferred<ClientResult<PairingInvitation>>()
        var beginCount = 0
        val security = object : AccountSecurityRepository by FakeAccountSecurity() {
            override suspend fun beginPairing(
                account: String,
                displayName: String,
                leaseSeconds: Long,
                rendezvousQr: String?
            ): ClientResult<PairingInvitation> {
                beginCount++
                return gate.await()
            }
        }
        val vm = open(security)
        vm.onAction(SettingsAction.Page(SettingsPage.PAIRING))
        vm.onAction(SettingsAction.ScanPairingQr(qr))
        vm.onAction(SettingsAction.ScanPairingQr(qr))
        runCurrent()
        assertEquals(PairingStep.STARTING, vm.state.value.pairing.step)
        assertEquals(1, beginCount)
        gate.complete(
            ClientResult.Failed(
                ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.REFUSED, statusName = PairingWireResult.EXPIRED)
            )
        )
        runCurrent()
        assertEquals(PairingStep.IDLE, vm.state.value.pairing.step)
        assertEquals(1, vm.state.value.pairing.scanAttempt)
    }

    @Test fun scanErrorsStayRetryableInIdleAndShowQrInsteadEntersInvitedFlow() = runTest(timeout = 5.seconds) {
        val qr = validDesktopRendezvousQr()
        val security = FakeAccountSecurity()
        val vm = open(security)
        vm.onAction(SettingsAction.Page(SettingsPage.PAIRING))

        // Invalid QR (contact card) keeps scanner active with inline error.
        vm.onAction(SettingsAction.ScanPairingQr("ramflux://contact/v3/abc"))
        runCurrent()
        assertEquals(PairingStep.IDLE, vm.state.value.pairing.step)
        assertEquals(1, vm.state.value.pairing.scanAttempt)
        assertEquals(
            org.ramflux.feature.settings.impl.R.string.settings_pairing_scan_invalid_qr,
            (vm.state.value.pairing.problem as org.ramflux.designsystem.UiText.Resource).id
        )
        assertTrue(security.calls.none { it.startsWith("begin") })

        // Core refusal codes keep scanner active with localized retryable copy.
        val cases = listOf(
            PairingWireResult.NODE_MISMATCH to org.ramflux.feature.settings.impl.R.string.settings_pairing_node_mismatch,
            PairingWireResult.EXPIRED to org.ramflux.feature.settings.impl.R.string.settings_pairing_scan_expired,
            PairingWireResult.REPLAY to org.ramflux.feature.settings.impl.R.string.settings_pairing_scan_replay,
            PairingWireResult.NOT_FOUND to org.ramflux.feature.settings.impl.R.string.settings_pairing_scan_not_found
        )
        var expectedAttempt = 1
        for ((wireCode, expectedStringRes) in cases) {
            security.begin = ClientResult.Failed(
                ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.REFUSED, statusName = wireCode)
            )
            vm.onAction(SettingsAction.ScanPairingQr(qr))
            runCurrent()
            expectedAttempt++
            assertEquals(PairingStep.IDLE, vm.state.value.pairing.step)
            assertEquals(expectedAttempt, vm.state.value.pairing.scanAttempt)
            assertEquals(wireCode, vm.state.value.pairing.result)
            assertEquals(
                expectedStringRes,
                (vm.state.value.pairing.problem as org.ramflux.designsystem.UiText.Resource).id
            )
        }

        // Secondary action ("Show QR code instead") switches cleanly to the phone-generates-QR flow.
        security.begin = ClientResult.Ready(PairingInvitation("op-show", 1u, 2_000_000_000, SecretBytes.take("{}".toByteArray())))
        security.statuses += ClientResult.Ready(state(PairingPhase.INVITED).copy(operationId = "op-show"))
        vm.onAction(SettingsAction.StartPairing)
        runCurrent()
        assertEquals(PairingStep.INVITED, vm.state.value.pairing.step)
        assertNull(security.beginRendezvousQrs.last())
        assertTrue(vm.state.value.pairing.invitationModules > 0)
    }
}
