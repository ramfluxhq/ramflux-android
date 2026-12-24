// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.settings

import kotlin.time.Duration.Companion.seconds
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
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestWatcher
import org.junit.runner.Description
import org.ramflux.data.AccountCatalog
import org.ramflux.data.AccountSummary
import org.ramflux.data.ClientResult
import org.ramflux.data.DeviceSummary
import org.ramflux.data.PairingInvitation
import org.ramflux.sdk.SecretBytes

@OptIn(ExperimentalCoroutinesApi::class)
class AdversarialPairingGateTest {

    @get:Rule
    val main = object : TestWatcher() {
        override fun starting(description: Description) {
            Dispatchers.setMain(StandardTestDispatcher())
        }

        override fun finished(description: Description) {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun matrix5NonPrimaryDeviceBlocksPairingFailClosedWhilePrimaryDeviceAdmitsPairing() = runTest(timeout = 5.seconds) {
        val secondaryAccounts = FakeSettingsAccounts().apply {
            result = ClientResult.Ready(
                AccountCatalog(
                    listOf(AccountSummary("a", "Work", unlocked = true, state = "unlocked", localDeviceIsPrimary = false)),
                    "a"
                )
            )
        }
        val secondaryDevices = FakeDeviceDirectory().apply {
            listing = { ClientResult.Ready(listOf(DeviceSummary("dev-linked", local = true, epoch = 1u))) }
        }
        val secondarySecurity = FakeAccountSecurity().apply {
            begin = ClientResult.Ready(PairingInvitation("op-sec", 1u, 1_900_000_000L, SecretBytes.take("{}".toByteArray())))
        }
        val secondaryVm = SettingsViewModel(
            secondaryAccounts,
            secondaryDevices,
            FakeAccountStatus(),
            FakeSettingsAppearance(),
            FakeSettingsSession(),
            FakeSettingsLanguage(),
            secondarySecurity
        )
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { secondaryVm.state.collect() }
        runCurrent()

        assertFalse("linked non-primary device must NOT advertise canLinkNewDevice", secondaryVm.state.value.canLinkNewDevice)
        secondaryVm.onAction(SettingsAction.Page(SettingsPage.PAIRING))
        secondaryVm.onAction(SettingsAction.StartPairing)
        secondaryVm.onAction(SettingsAction.ScanPairingQr("ramflux://pair?code=test"))
        runCurrent()
        assertEquals("non-primary device must block navigation to PAIRING page", SettingsPage.GENERAL, secondaryVm.state.value.page)
        assertEquals(PairingStep.IDLE, secondaryVm.state.value.pairing.step)
        assertTrue("non-primary device must issue ZERO pairing SDK calls", secondarySecurity.calls.none { it.contains("pair") })

        val primaryAccounts = FakeSettingsAccounts().apply {
            result = ClientResult.Ready(
                AccountCatalog(
                    listOf(AccountSummary("a", "Work", unlocked = true, state = "unlocked", localDeviceIsPrimary = true)),
                    "a"
                )
            )
        }
        val primaryDevices = FakeDeviceDirectory().apply {
            listing = { ClientResult.Ready(listOf(DeviceSummary("dev-pri", local = true, epoch = 1u, isPrimary = true))) }
        }
        val primarySecurity = FakeAccountSecurity().apply {
            begin = ClientResult.Ready(PairingInvitation("op-pri", 1u, 1_900_000_000L, SecretBytes.take("{}".toByteArray())))
        }
        val primaryVm = SettingsViewModel(
            primaryAccounts,
            primaryDevices,
            FakeAccountStatus(),
            FakeSettingsAppearance(),
            FakeSettingsSession(),
            FakeSettingsLanguage(),
            primarySecurity
        )
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { primaryVm.state.collect() }
        runCurrent()

        assertTrue("primary device MUST advertise canLinkNewDevice", primaryVm.state.value.canLinkNewDevice)
        primaryVm.onAction(SettingsAction.Page(SettingsPage.PAIRING))
        runCurrent()
        assertEquals(SettingsPage.PAIRING, primaryVm.state.value.page)
    }
}
