// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.sdk

import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class NetworkChangedTest {
    @Test fun fakeAbiValidatesNetworkChangedInputs() {
        val abi = FakeAbi()
        val core = abi.newClient()

        assertEquals(0, abi.networkChanged(core, NetworkChangeKind.AVAILABLE.code, "wifi".encodeToByteArray()))
        assertEquals(0, abi.networkChanged(core, NetworkChangeKind.CHANGED.code, "cellular".encodeToByteArray()))
        assertEquals(0, abi.networkChanged(core, NetworkChangeKind.LOST.code, null))
        assertEquals(
            listOf(
                FakeAbi.NetworkChangeEvent(core, 0, "wifi"),
                FakeAbi.NetworkChangeEvent(core, 1, "cellular"),
                FakeAbi.NetworkChangeEvent(core, 2, null),
            ),
            abi.networkChanges,
        )

        assertEquals(1, abi.networkChanged(core, -1, null))
        assertEquals(1, abi.networkChanged(core, 3, null))
        assertEquals(1, abi.networkChanged(core, 0, ByteArray(257) { 'a'.code.toByte() }))
        assertEquals(1, abi.networkChanged(999_999L, 0, null))

        abi.close(core)
        assertEquals(1, abi.networkChanged(core, 0, null))
    }

    @Test fun coreClientNotifiesNetworkChangesAndGuardsClose() = runTest(timeout = 5.seconds) {
        val abi = FakeAbi()
        val client = (
            CoreClient.open(abi, "/test/network-client", "a".repeat(64), StandardTestDispatcher(testScheduler))
                as CoreResult.Success
            ).value
        val core = abi.handles.single()

        assertEquals(0, client.notifyNetworkChanged(NetworkChangeKind.AVAILABLE, "wifi"))
        assertEquals(0, client.notifyNetworkChanged(NetworkChangeKind.CHANGED, "vpn"))
        assertEquals(0, client.notifyNetworkChanged(NetworkChangeKind.LOST, "ignored-on-lost"))
        assertEquals(0, client.notifyNetworkChanged(NetworkChangeKind.CHANGED, "x".repeat(300)))

        assertEquals(
            listOf(
                FakeAbi.NetworkChangeEvent(core, 0, "wifi"),
                FakeAbi.NetworkChangeEvent(core, 1, "vpn"),
                FakeAbi.NetworkChangeEvent(core, 2, null),
                FakeAbi.NetworkChangeEvent(core, 1, "x".repeat(256)),
            ),
            abi.networkChanges,
        )

        client.close()
        abi.networkChanges.clear()
        assertEquals(CoreClient.CLOSED_STATUS, client.notifyNetworkChanged(NetworkChangeKind.AVAILABLE, "wifi"))
        assertTrue(abi.networkChanges.isEmpty())
    }

    @Test fun androidCoreHostOnlyForwardsWhileRunning() = runTest(timeout = 5.seconds) {
        val base = FakeAbi()
        val native = object : NativeCore by base {
            override fun suspendClient(core: Long): Int = 0
            override fun resumeClient(core: Long): Int = 0
        }
        val host = AndroidCoreHost(native, "/test/network-host", "a".repeat(64))

        // Stopped: safe non-blocking no-op.
        assertNull(host.notifyNetworkChanged(NetworkChangeKind.AVAILABLE, "wifi"))
        assertTrue(base.networkChanges.isEmpty())

        // Running: forwards to native core.
        val openResult = host.foreground()
        assertTrue(openResult is CoreResult.Success)
        assertEquals(0, host.notifyNetworkChanged(NetworkChangeKind.AVAILABLE, "wifi"))
        assertEquals(0, host.notifyNetworkChanged(NetworkChangeKind.CHANGED, "cellular"))
        assertEquals(2, base.networkChanges.size)

        // Suspended: safe non-blocking no-op.
        val bgResult = host.background()
        assertTrue(bgResult is CoreResult.Success)
        assertNull(host.notifyNetworkChanged(NetworkChangeKind.LOST, null))
        assertEquals(2, base.networkChanges.size)

        // Resumed: forwards again.
        val resumeResult = host.foreground()
        assertTrue(resumeResult is CoreResult.Success)
        assertEquals(0, host.notifyNetworkChanged(NetworkChangeKind.AVAILABLE, "ethernet"))
        assertEquals(
            listOf(0 to "wifi", 1 to "cellular", 0 to "ethernet"),
            base.networkChanges.map { it.kind to it.label },
        )
    }

    @Test fun androidCoreHostStaysRunningWhenSuspendReturnsAccountBusy() = runTest(timeout = 5.seconds) {
        var suspendCalls = 0
        val base = FakeAbi()
        val native = object : NativeCore by base {
            override fun suspendClient(core: Long): Int {
                suspendCalls++
                return if (suspendCalls == 1) SdkStatus.ACCOUNT_BUSY.code else 0
            }

            override fun resumeClient(core: Long): Int = 0
        }
        val host = AndroidCoreHost(native, "/test/busy-suspend", "a".repeat(64))
        assertTrue(host.foreground() is CoreResult.Success)

        // First suspend refuses with AccountBusy: host stays Running so SDK calls and network hints keep working.
        val first = host.background()
        assertTrue(first is CoreResult.Failure && first.error.code == SdkStatus.ACCOUNT_BUSY.code)
        assertTrue(host.state.value is HostState.Running)
        assertEquals(0, host.notifyNetworkChanged(NetworkChangeKind.CHANGED, "wifi"))

        // Second suspend actually invokes native suspendClient and transitions to Suspended.
        val second = host.background()
        assertTrue(second is CoreResult.Success)
        assertEquals(2, suspendCalls)
        assertTrue(host.state.value is HostState.Suspended)
    }

    @Test fun androidCoreHostForwardsPreResumeNetworkStrictlyBeforeResumeAndNotWhenAlreadyRunning() = runTest(timeout = 5.seconds) {
        val timeline = mutableListOf<String>()
        val base = FakeAbi()
        val native = object : NativeCore by base {
            override fun networkChanged(core: Long, kind: Int, label: ByteArray?): Int {
                timeline += "networkChanged:$kind:${label?.decodeToString()}"
                return base.networkChanged(core, kind, label)
            }

            override fun suspendClient(core: Long): Int {
                timeline += "suspend"
                return 0
            }

            override fun resumeClient(core: Long): Int {
                timeline += "resume"
                return 0
            }
        }
        val host = AndroidCoreHost(native, "/test/pre-resume-order", "a".repeat(64))

        // Cold start: pre-resume network hint is ignored because no suspended handle exists yet.
        assertTrue(host.foreground(NetworkChangeKind.AVAILABLE to "wifi") is CoreResult.Success)
        assertTrue(timeline.isEmpty())

        // Negative control: calling foreground while already Running never fires networkChanged or resume.
        assertTrue(host.foreground(NetworkChangeKind.AVAILABLE to "wifi") is CoreResult.Success)
        assertTrue(timeline.isEmpty())

        // Suspend, verify live notifyNetworkChanged while suspended stays a no-op, then resume with AVAILABLE.
        assertTrue(host.background() is CoreResult.Success)
        assertNull(host.notifyNetworkChanged(NetworkChangeKind.LOST, null))
        assertEquals(listOf("suspend"), timeline)

        assertTrue(host.foreground(NetworkChangeKind.AVAILABLE to "cellular") is CoreResult.Success)
        assertEquals(
            listOf("suspend", "networkChanged:0:cellular", "resume"),
            timeline,
        )
        assertTrue(host.state.value is HostState.Running)
    }
}
