// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.settings

import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.ramflux.data.AvatarAvailability
import org.ramflux.data.AvatarRepository
import org.ramflux.data.AvatarRevision
import org.ramflux.data.ClientFailureKind
import org.ramflux.data.ClientOutcome
import org.ramflux.data.ClientProblem
import org.ramflux.data.ClientResult
import org.ramflux.data.ContactAvatarState
import org.ramflux.data.OwnAvatarState

@OptIn(ExperimentalCoroutinesApi::class)
class SettingsAvatarTest {
    @Before fun main() = Dispatchers.setMain(StandardTestDispatcher())

    @After fun reset() = Dispatchers.resetMain()

    private class FakeAvatarRepo : AvatarRepository {
        var own = OwnAvatarState(AvatarRevision("1", 2uL), true, AvatarAvailability.READY, "published", "/tmp/avatar.png")
        var removeProblem: ClientProblem? = null
        var removedCount = 0

        override suspend fun getOwn(account: String, includeBytes: Boolean): ClientResult<OwnAvatarState> = ClientResult.Ready(own)

        override suspend fun setOwn(
            account: String,
            pngBytes: ByteArray,
            expectedRevision: AvatarRevision?,
            operationId: String
        ): ClientResult<OwnAvatarState> = ClientResult.Ready(own)

        override suspend fun removeOwn(
            account: String,
            expectedRevision: AvatarRevision,
            operationId: String
        ): ClientResult<OwnAvatarState> {
            removeProblem?.let { return ClientResult.Failed(it) }
            removedCount++
            own = OwnAvatarState(AvatarRevision("1", 3uL), false, AvatarAvailability.NONE, "pending", null)
            return ClientResult.Ready(own)
        }

        override suspend fun getContact(account: String, contact: String, includeBytes: Boolean): ClientResult<ContactAvatarState> =
            ClientResult.Ready(ContactAvatarState(contact, AvatarRevision("0", 0uL), false, AvatarAvailability.NONE, null))
    }

    private fun TestScope.observe(vm: SettingsViewModel) {
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect() }
    }

    @Test fun loadsOwnAvatarAndRemovesAfterConfirmation() = runTest(timeout = 5.seconds) {
        val avatars = FakeAvatarRepo()
        val vm = SettingsViewModel(
            FakeSettingsAccounts(),
            FakeDeviceDirectory(),
            FakeAccountStatus(),
            FakeSettingsAppearance(),
            FakeSettingsSession(),
            FakeSettingsLanguage(),
            FakeAccountSecurity(),
            avatars
        )
        observe(vm)
        vm.onAction(SettingsAction.Refresh)
        runCurrent()
        assertTrue(vm.state.value.avatar.hasAvatar)
        assertEquals("/tmp/avatar.png", vm.state.value.avatar.localPath)

        vm.onAction(SettingsAction.RequestRemoveAvatar)
        runCurrent()
        assertTrue(vm.state.value.avatar.confirmRemove)
        vm.onAction(SettingsAction.ConfirmRemoveAvatar)
        runCurrent()
        assertEquals(1, avatars.removedCount)
        assertFalse(vm.state.value.avatar.hasAvatar)
        assertNull(vm.state.value.avatar.localPath)
        assertFalse(vm.state.value.avatar.confirmRemove)
    }

    @Test fun avatarConflictReloadsRevisionAndShowsInlineProblem() = runTest(timeout = 5.seconds) {
        val avatars = FakeAvatarRepo()
        val vm = SettingsViewModel(
            FakeSettingsAccounts(),
            FakeDeviceDirectory(),
            FakeAccountStatus(),
            FakeSettingsAppearance(),
            FakeSettingsSession(),
            FakeSettingsLanguage(),
            FakeAccountSecurity(),
            avatars
        )
        observe(vm)
        vm.onAction(SettingsAction.Refresh)
        runCurrent()

        avatars.removeProblem = ClientProblem(ClientFailureKind.FAILED, 18, ClientOutcome.REFUSED, statusName = "avatar_conflict")
        avatars.own = OwnAvatarState(AvatarRevision("1", 5uL), true, AvatarAvailability.READY, "published", "/tmp/avatar_v5.png")
        vm.onAction(SettingsAction.RequestRemoveAvatar)
        vm.onAction(SettingsAction.ConfirmRemoveAvatar)
        runCurrent()
        assertEquals("/tmp/avatar_v5.png", vm.state.value.avatar.localPath)
        assertTrue(vm.state.value.avatar.problem != null)
    }

    @Test fun refreshSkipsGetOwnWhileAvatarOperationInFlightAndReadFailureShowsInlineError() = runTest(timeout = 5.seconds) {
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        var getOwnCalls = 0
        val avatars = object : AvatarRepository {
            override suspend fun getOwn(account: String, includeBytes: Boolean): ClientResult<OwnAvatarState> {
                getOwnCalls++
                return ClientResult.Ready(
                    OwnAvatarState(AvatarRevision("1", 1uL), true, AvatarAvailability.READY, "published", "/tmp/old.png")
                )
            }

            override suspend fun setOwn(
                account: String,
                pngBytes: ByteArray,
                expectedRevision: AvatarRevision?,
                operationId: String
            ): ClientResult<OwnAvatarState> = ClientResult.Ready(
                OwnAvatarState(AvatarRevision("1", 2uL), true, AvatarAvailability.READY, "published", "/tmp/new.png")
            )

            override suspend fun removeOwn(
                account: String,
                expectedRevision: AvatarRevision,
                operationId: String
            ): ClientResult<OwnAvatarState> {
                gate.await()
                return ClientResult.Ready(
                    OwnAvatarState(AvatarRevision("1", 3uL), false, AvatarAvailability.NONE, "published", null)
                )
            }

            override suspend fun getContact(account: String, contact: String, includeBytes: Boolean): ClientResult<ContactAvatarState> =
                ClientResult.Ready(ContactAvatarState(contact, AvatarRevision("0", 0uL), false, AvatarAvailability.NONE, null))
        }
        val vm = SettingsViewModel(
            FakeSettingsAccounts(),
            FakeDeviceDirectory(),
            FakeAccountStatus(),
            FakeSettingsAppearance(),
            FakeSettingsSession(),
            FakeSettingsLanguage(),
            FakeAccountSecurity(),
            avatars
        )
        observe(vm)
        vm.onAction(SettingsAction.Refresh)
        runCurrent()
        assertEquals(1, getOwnCalls)

        vm.onAction(SettingsAction.RequestRemoveAvatar)
        vm.onAction(SettingsAction.ConfirmRemoveAvatar)
        runCurrent()
        assertTrue(vm.state.value.avatar.working)

        // ON_RESUME refresh while avatarJob is active must NOT call getOwn or clobber avatar.working.
        vm.onAction(SettingsAction.Refresh)
        runCurrent()
        assertEquals(1, getOwnCalls)
        assertTrue(vm.state.value.avatar.working)

        gate.complete(Unit)
        runCurrent()
        assertFalse(vm.state.value.avatar.working)
        assertFalse(vm.state.value.avatar.hasAvatar)

        vm.onAction(SettingsAction.AvatarReadFailed)
        runCurrent()
        assertTrue(vm.state.value.avatar.problem != null)
    }
}
