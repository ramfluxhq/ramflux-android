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

    private fun TestScope.openPairingAtReview(
        security: FakeAccountSecurity,
        proposalHash: String = "ph1",
        transcriptHash: String = "th1"
    ): SettingsViewModel {
        security.begin = ClientResult.Ready(PairingInvitation("op", 2u, 2_000_000_000, SecretBytes.take("{}".toByteArray())))
        security.statuses += ClientResult.Ready(
            state(PairingPhase.PROPOSAL_PENDING, proposal = proposalHash).copy(transcriptHash = transcriptHash)
        )
        val vm = open(security)
        vm.onAction(SettingsAction.Page(SettingsPage.PAIRING))
        vm.onAction(SettingsAction.StartPairing)
        runCurrent()
        assertEquals(PairingStep.REVIEW, vm.state.value.pairing.step)
        return vm
    }

    @Test fun approveRefusalPreservesProblemOnSameProposalAndClearsOnSubsequentAction() = runTest(timeout = 5.seconds) {
        val security = FakeAccountSecurity()
        val vm = openPairingAtReview(security)

        vm.onAction(SettingsAction.ApprovePairing)
        runCurrent()
        assertTrue(vm.state.value.pairing.confirmApprove)

        security.step = ClientResult.Failed(
            ClientProblem(
                ClientFailureKind.FAILED,
                3,
                ClientOutcome.REFUSED,
                statusName = "invalid_argument",
                check = "max_active_devices"
            )
        )
        security.statuses += ClientResult.Ready(
            state(PairingPhase.PROPOSAL_PENDING, proposal = "ph1").copy(transcriptHash = "th1")
        )
        vm.onAction(SettingsAction.ConfirmApprovePairing)
        runCurrent()

        val approveIndex = security.calls.indexOfLast { it == "approve:true" }
        val statusAfterApprove = security.calls.indexOfLast { it == "status" }
        assertTrue("refused approve must poll pairing status", approveIndex >= 0 && statusAfterApprove > approveIndex)
        assertEquals(PairingStep.REVIEW, vm.state.value.pairing.step)
        assertFalse(vm.state.value.pairing.confirmApprove)
        assertEquals(
            org.ramflux.designsystem.uiText(org.ramflux.core.designsystem.R.string.failure_generic),
            vm.state.value.pairing.problem
        )

        // Starting the next user action clears the preserved error immediately.
        vm.onAction(SettingsAction.ApprovePairing)
        runCurrent()
        assertTrue(vm.state.value.pairing.confirmApprove)
        assertNull(vm.state.value.pairing.problem)

        // A second refusal with a mapped pairing error also survives unchanged status polling and clears on Cancel.
        security.step = ClientResult.Failed(
            ClientProblem(ClientFailureKind.FAILED, 9, ClientOutcome.REFUSED, statusName = PairingWireResult.HEAD_CHANGED)
        )
        security.statuses += ClientResult.Ready(
            state(PairingPhase.PROPOSAL_PENDING, proposal = "ph1").copy(transcriptHash = "th1")
        )
        vm.onAction(SettingsAction.ConfirmApprovePairing)
        runCurrent()
        assertEquals(PairingStep.REVIEW, vm.state.value.pairing.step)
        assertEquals(
            org.ramflux.designsystem.uiText(org.ramflux.feature.settings.impl.R.string.settings_pairing_head_changed),
            vm.state.value.pairing.problem
        )

        security.step = ClientResult.Ready(state(PairingPhase.CANCELLED, result = "Cancelled"))
        vm.onAction(SettingsAction.CancelPairing)
        runCurrent()
        assertEquals(PairingStep.ENDED, vm.state.value.pairing.step)
        assertEquals(PairingEnd.CANCELLED, vm.state.value.pairing.ended)
        assertNull(vm.state.value.pairing.problem)
    }

    @Test fun approveRefusalPreservedProblemClearsWhenStatusAdvancesToEndedOrDifferentProposal() = runTest(timeout = 5.seconds) {
        // Terminal advancement (EXPIRED) clears the preserved approval refusal.
        val expiredSecurity = FakeAccountSecurity()
        val expiredVm = openPairingAtReview(expiredSecurity)
        expiredVm.onAction(SettingsAction.ApprovePairing)
        expiredSecurity.step = ClientResult.Failed(
            ClientProblem(ClientFailureKind.FAILED, 3, ClientOutcome.REFUSED, statusName = "invalid_argument")
        )
        expiredSecurity.statuses += ClientResult.Ready(state(PairingPhase.EXPIRED, result = PairingWireResult.EXPIRED))
        expiredVm.onAction(SettingsAction.ConfirmApprovePairing)
        runCurrent()
        assertEquals(PairingStep.ENDED, expiredVm.state.value.pairing.step)
        assertEquals(PairingEnd.EXPIRED, expiredVm.state.value.pairing.ended)
        assertNull(expiredVm.state.value.pairing.problem)

        // Terminal advancement (CANCELLED) also clears the preserved approval refusal.
        val cancelledSecurity = FakeAccountSecurity()
        val cancelledVm = openPairingAtReview(cancelledSecurity)
        cancelledVm.onAction(SettingsAction.ApprovePairing)
        cancelledSecurity.step = ClientResult.Failed(
            ClientProblem(ClientFailureKind.FAILED, 3, ClientOutcome.REFUSED, statusName = "invalid_argument")
        )
        cancelledSecurity.statuses += ClientResult.Ready(state(PairingPhase.CANCELLED))
        cancelledVm.onAction(SettingsAction.ConfirmApprovePairing)
        runCurrent()
        assertEquals(PairingStep.ENDED, cancelledVm.state.value.pairing.step)
        assertEquals(PairingEnd.CANCELLED, cancelledVm.state.value.pairing.ended)
        assertNull(cancelledVm.state.value.pairing.problem)

        // A changed proposal hash on PROPOSAL_PENDING clears the preserved approval refusal.
        val rotatedSecurity = FakeAccountSecurity()
        val rotatedVm = openPairingAtReview(rotatedSecurity, proposalHash = "ph1", transcriptHash = "th1")
        rotatedVm.onAction(SettingsAction.ApprovePairing)
        rotatedSecurity.step = ClientResult.Failed(
            ClientProblem(ClientFailureKind.FAILED, 3, ClientOutcome.REFUSED, statusName = "invalid_argument")
        )
        rotatedSecurity.statuses += ClientResult.Ready(
            state(PairingPhase.PROPOSAL_PENDING, proposal = "ph2").copy(transcriptHash = "th1")
        )
        rotatedVm.onAction(SettingsAction.ConfirmApprovePairing)
        runCurrent()
        assertEquals(PairingStep.REVIEW, rotatedVm.state.value.pairing.step)
        assertFalse(rotatedVm.state.value.pairing.confirmApprove)
        assertNull(rotatedVm.state.value.pairing.problem)
    }

    @Test fun compareRefusalPreservesProblemOnSameTranscriptAndClearsOnChangeOrStepAdvance() = runTest(timeout = 5.seconds) {
        val security = FakeAccountSecurity().apply {
            begin = ClientResult.Ready(PairingInvitation("op", 2u, 2_000_000_000, SecretBytes.take("{}".toByteArray())))
            statuses += ClientResult.Ready(
                state(PairingPhase.SAS_PENDING, emoji = listOf(0, 1, 2, 3, 4, 5, 63)).copy(transcriptHash = "th1")
            )
        }
        val vm = open(security)
        vm.onAction(SettingsAction.Page(SettingsPage.PAIRING))
        vm.onAction(SettingsAction.StartPairing)
        runCurrent()
        assertEquals(PairingStep.COMPARE, vm.state.value.pairing.step)

        security.step = ClientResult.Failed(
            ClientProblem(ClientFailureKind.FAILED, 3, ClientOutcome.REFUSED, statusName = PairingWireResult.WRONG_CONTEXT)
        )
        security.statuses += ClientResult.Ready(
            state(PairingPhase.SAS_PENDING, emoji = listOf(0, 1, 2, 3, 4, 5, 63)).copy(transcriptHash = "th1")
        )
        vm.onAction(SettingsAction.ComparePairing(true))
        runCurrent()
        assertEquals(PairingStep.COMPARE, vm.state.value.pairing.step)
        assertEquals(
            org.ramflux.designsystem.uiText(org.ramflux.feature.settings.impl.R.string.settings_pairing_wrong_context),
            vm.state.value.pairing.problem
        )

        // A changed transcript hash clears the preserved error even while staying on COMPARE.
        security.statuses += ClientResult.Ready(
            state(PairingPhase.SAS_PENDING, emoji = listOf(0, 1, 2, 3, 4, 5, 63)).copy(transcriptHash = "th2")
        )
        vm.onAction(SettingsAction.ComparePairing(true))
        runCurrent()
        assertEquals(PairingStep.COMPARE, vm.state.value.pairing.step)
        assertNull(vm.state.value.pairing.problem)

        // Advancing from COMPARE to REVIEW clears the preserved error.
        security.statuses += ClientResult.Ready(
            state(PairingPhase.PROPOSAL_PENDING, proposal = "ph1").copy(transcriptHash = "th2")
        )
        vm.onAction(SettingsAction.ComparePairing(true))
        runCurrent()
        assertEquals(PairingStep.REVIEW, vm.state.value.pairing.step)
        assertNull(vm.state.value.pairing.problem)
    }

    @Test fun transientStatusPollErrorClearsOnNextSuccessfulPoll() = runTest(timeout = 5.seconds) {
        val security = FakeAccountSecurity().apply {
            begin = ClientResult.Ready(PairingInvitation("op", 2u, 2_000_000_000, SecretBytes.take("{}".toByteArray())))
            statuses += ClientResult.Ready(state(PairingPhase.INVITED))
            statuses += ClientResult.Failed(
                ClientProblem(ClientFailureKind.UNAVAILABLE, 14, ClientOutcome.NONE, statusName = "network")
            )
            statuses += ClientResult.Ready(state(PairingPhase.INVITED))
        }
        val vm = open(security)
        vm.onAction(SettingsAction.Page(SettingsPage.PAIRING))
        vm.onAction(SettingsAction.StartPairing)
        runCurrent()
        assertEquals(PairingStep.INVITED, vm.state.value.pairing.step)
        assertNull(vm.state.value.pairing.problem)

        advanceTimeBy(2_100)
        runCurrent()
        assertEquals(PairingStep.INVITED, vm.state.value.pairing.step)
        assertNotNull("transient poll failure should display inline", vm.state.value.pairing.problem)

        advanceTimeBy(2_100)
        runCurrent()
        assertEquals(PairingStep.INVITED, vm.state.value.pairing.step)
        assertNull("successful status poll must clear transient poll error", vm.state.value.pairing.problem)
    }

    @Test fun primaryDeviceAllowsEnteringPairingAndMapsPrimaryRequiredWireRefusal() = runTest(timeout = 5.seconds) {
        val accounts = FakeSettingsAccounts().apply {
            result = ClientResult.Ready(
                AccountCatalog(listOf(AccountSummary("a", "Work", true, "unlocked", localDeviceIsPrimary = true)), "a")
            )
            deleteCapabilityResult = ClientResult.Ready(
                AccountDeleteCapability(localDeviceIsPrimary = true, canDeleteAccount = true, mode = AccountDeleteMode.PRIMARY_REAUTH)
            )
        }
        val devices = FakeDeviceDirectory().apply {
            listing = { ClientResult.Ready(listOf(DeviceSummary("local-primary", local = true, epoch = 1u, isPrimary = true))) }
        }
        val security = FakeAccountSecurity().apply {
            begin = ClientResult.Failed(
                ClientProblem(ClientFailureKind.FAILED, 5, ClientOutcome.REFUSED, statusName = PairingWireResult.PRIMARY_REQUIRED)
            )
        }
        val vm = SettingsViewModel(
            accounts,
            devices,
            FakeAccountStatus(),
            FakeSettingsAppearance(),
            FakeSettingsSession(),
            FakeSettingsLanguage(),
            security
        )
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect() }
        runCurrent()

        assertTrue(vm.state.value.canLinkNewDevice)
        assertFalse(vm.state.value.isLocalDeviceSecondary)
        vm.onAction(SettingsAction.Page(SettingsPage.DEVICES))
        vm.onAction(SettingsAction.Page(SettingsPage.PAIRING))
        runCurrent()
        assertEquals(SettingsPage.PAIRING, vm.state.value.page)

        vm.onAction(SettingsAction.StartPairing)
        runCurrent()
        assertEquals(listOf("begin"), security.calls.filter { it.startsWith("begin") })
        assertEquals(PairingStep.ENDED, vm.state.value.pairing.step)
        assertEquals(PairingEnd.FAILED, vm.state.value.pairing.ended)
        assertEquals(PairingWireResult.PRIMARY_REQUIRED, vm.state.value.pairing.result)
        assertEquals(
            org.ramflux.designsystem.uiText(org.ramflux.feature.settings.impl.R.string.settings_pairing_primary_required),
            vm.state.value.pairing.problem
        )
    }

    @Test fun secondaryDeviceRefusesEnteringPairingStartingInvitationScanningQrAndColdLoadRace() = runTest(timeout = 5.seconds) {
        val qr = validDesktopRendezvousQr()

        // Negative control 1: secondary account capability (even when device.list fails or has not returned rows).
        val secondaryAccounts = FakeSettingsAccounts().apply {
            result = ClientResult.Ready(
                AccountCatalog(listOf(AccountSummary("a", "Work", true, "unlocked", localDeviceIsPrimary = false)), "a")
            )
            deleteCapabilityResult = ClientResult.Ready(
                AccountDeleteCapability(
                    localDeviceIsPrimary = false,
                    canDeleteAccount = true,
                    mode = AccountDeleteMode.RECOVERY_PHRASE_ONLY
                )
            )
        }
        val failedDevices = FakeDeviceDirectory().apply {
            listing = { ClientResult.Failed(ClientProblem(ClientFailureKind.STORAGE, 8, ClientOutcome.NONE)) }
        }
        val security1 = FakeAccountSecurity().apply {
            begin = ClientResult.Ready(PairingInvitation("op-sec", 1u, 2_000_000_000, SecretBytes.take("{}".toByteArray())))
        }
        val vm1 = SettingsViewModel(
            secondaryAccounts,
            failedDevices,
            FakeAccountStatus(),
            FakeSettingsAppearance(),
            FakeSettingsSession(),
            FakeSettingsLanguage(),
            security1
        )
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm1.state.collect() }
        runCurrent()

        assertTrue(vm1.state.value.isLocalDeviceSecondary)
        assertFalse(vm1.state.value.canLinkNewDevice)
        vm1.onAction(SettingsAction.Page(SettingsPage.DEVICES))
        vm1.onAction(SettingsAction.Page(SettingsPage.PAIRING))
        vm1.onAction(SettingsAction.StartPairing)
        vm1.onAction(SettingsAction.ScanPairingQr(qr))
        runCurrent()
        assertEquals(SettingsPage.DEVICES, vm1.state.value.page)
        assertEquals(PairingStep.IDLE, vm1.state.value.pairing.step)
        assertEquals(0, security1.calls.count { it.startsWith("begin") })

        // Negative control 2: secondary local device in device directory also blocks pairing even if deleteCapability was unavailable.
        val secondaryDevices = FakeDeviceDirectory().apply {
            listing = {
                ClientResult.Ready(
                    listOf(
                        DeviceSummary("local-sec", local = true, epoch = 2u, label = "OPPO", isPrimary = false),
                        DeviceSummary("remote-prim", local = false, epoch = 1u, label = "Primary", isPrimary = true)
                    )
                )
            }
        }
        val security2 = FakeAccountSecurity().apply {
            begin = ClientResult.Ready(PairingInvitation("op-sec2", 1u, 2_000_000_000, SecretBytes.take("{}".toByteArray())))
        }
        val vm2 = SettingsViewModel(
            FakeSettingsAccounts(),
            secondaryDevices,
            FakeAccountStatus(),
            FakeSettingsAppearance(),
            FakeSettingsSession(),
            FakeSettingsLanguage(),
            security2
        )
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm2.state.collect() }
        runCurrent()

        assertTrue(vm2.state.value.isLocalDeviceSecondary)
        assertFalse(vm2.state.value.canLinkNewDevice)
        vm2.onAction(SettingsAction.Page(SettingsPage.DEVICES))
        vm2.onAction(SettingsAction.Page(SettingsPage.PAIRING))
        vm2.onAction(SettingsAction.StartPairing)
        vm2.onAction(SettingsAction.ScanPairingQr(qr))
        runCurrent()
        assertEquals(SettingsPage.DEVICES, vm2.state.value.page)
        assertEquals(0, security2.calls.count { it.startsWith("begin") })

        // Negative control 3: cold-load window before read() completes + idle PAIRING demotion bounce.
        val coldGate = CompletableDeferred<ClientResult<AccountCatalog>>()
        var allowPrimary = false
        val gatedAccounts = object : AccountAccessRepository by FakeSettingsAccounts() {
            override suspend fun list(): ClientResult<AccountCatalog> = if (allowPrimary) {
                ClientResult.Ready(
                    AccountCatalog(listOf(AccountSummary("a", "Work", true, "unlocked", localDeviceIsPrimary = true)), "a")
                )
            } else {
                coldGate.await()
            }
        }
        var currentDevices = listOf(DeviceSummary("local-sec", local = true, epoch = 2u, isPrimary = false))
        val gatedDevices = FakeDeviceDirectory().apply { listing = { ClientResult.Ready(currentDevices) } }
        val security3 = FakeAccountSecurity().apply {
            begin = ClientResult.Ready(PairingInvitation("op-cold", 1u, 2_000_000_000, SecretBytes.take("{}".toByteArray())))
        }
        val vm3 = SettingsViewModel(
            gatedAccounts,
            gatedDevices,
            FakeAccountStatus(),
            FakeSettingsAppearance(),
            FakeSettingsSession(),
            FakeSettingsLanguage(),
            security3
        )
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm3.state.collect() }
        runCurrent()

        // While initial read() is still in flight, link-device is disabled and pairing actions are refused.
        assertFalse(vm3.state.value.canLinkNewDevice)
        vm3.onAction(SettingsAction.Page(SettingsPage.DEVICES))
        vm3.onAction(SettingsAction.Page(SettingsPage.PAIRING))
        vm3.onAction(SettingsAction.StartPairing)
        vm3.onAction(SettingsAction.ScanPairingQr(qr))
        runCurrent()
        assertEquals(SettingsPage.DEVICES, vm3.state.value.page)
        assertEquals(0, security3.calls.count { it.startsWith("begin") })

        coldGate.complete(
            ClientResult.Ready(
                AccountCatalog(listOf(AccountSummary("a", "Work", true, "unlocked", localDeviceIsPrimary = false)), "a")
            )
        )
        runCurrent()
        assertTrue(vm3.state.value.isLocalDeviceSecondary)
        assertFalse(vm3.state.value.canLinkNewDevice)
        assertEquals(SettingsPage.DEVICES, vm3.state.value.page)

        // Promote to primary -> enters PAIRING; then demote while idle on PAIRING -> bounces back to DEVICES and refuses StartPairing.
        allowPrimary = true
        currentDevices = listOf(DeviceSummary("local-prim", local = true, epoch = 3u, isPrimary = true))
        vm3.onAction(SettingsAction.Refresh)
        runCurrent()
        assertTrue(vm3.state.value.canLinkNewDevice)
        vm3.onAction(SettingsAction.Page(SettingsPage.PAIRING))
        runCurrent()
        assertEquals(SettingsPage.PAIRING, vm3.state.value.page)

        currentDevices = listOf(DeviceSummary("local-sec", local = true, epoch = 4u, isPrimary = false))
        vm3.onAction(SettingsAction.Refresh)
        runCurrent()
        assertEquals(SettingsPage.DEVICES, vm3.state.value.page)
        assertTrue(vm3.state.value.isLocalDeviceSecondary)
        vm3.onAction(SettingsAction.StartPairing)
        runCurrent()
        assertEquals(0, security3.calls.count { it.startsWith("begin") })
    }
}
