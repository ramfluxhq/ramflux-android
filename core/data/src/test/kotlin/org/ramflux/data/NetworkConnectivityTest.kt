// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data

import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class NetworkConnectivityTest {
    @Test fun trackerEmitsAvailableChangedAndLostTransitions() {
        val tracker = NetworkTransitionTracker(initialOnline = false)

        // Offline -> online on Wi-Fi emits AVAILABLE(0) with "wifi".
        val available = tracker.onNetworkUpdate("net-1", hasInternet = true, transportLabel = "wifi")
        assertTrue(available.online)
        assertTrue(available.notifyOutbox)
        assertEquals(NetworkChange(NetworkChangeKind.AVAILABLE, "wifi"), available.change)

        // Repeated capability update on same network + transport is deduplicated.
        val duplicate = tracker.onNetworkUpdate("net-1", hasInternet = true, transportLabel = "wifi")
        assertTrue(duplicate.online)
        assertFalse(duplicate.notifyOutbox)
        assertNull(duplicate.change)

        // Initial interface observation on current network does not fire a spurious CHANGED.
        val initialIface = tracker.onInterfaceChanged("net-1", "wlan0", "wifi")
        assertTrue(initialIface.online)
        assertFalse(initialIface.notifyOutbox)
        assertNull(initialIface.change)

        // Interface switch while online emits CHANGED(1) with transport label.
        val switchedIface = tracker.onInterfaceChanged("net-1", "tun0", "vpn")
        assertTrue(switchedIface.online)
        assertTrue(switchedIface.notifyOutbox)
        assertEquals(NetworkChange(NetworkChangeKind.CHANGED, "vpn"), switchedIface.change)

        // Transport/network handover while online emits CHANGED(1) with new transport label.
        val handover = tracker.onNetworkUpdate("net-2", hasInternet = true, transportLabel = "cellular")
        assertTrue(handover.online)
        assertTrue(handover.notifyOutbox)
        assertEquals(NetworkChange(NetworkChangeKind.CHANGED, "cellular"), handover.change)

        // Online -> offline via onLost emits LOST(2) with null label.
        val lost = tracker.onNetworkLost(fallbackNetwork = null, fallbackOnline = false, fallbackTransport = null)
        assertFalse(lost.online)
        assertFalse(lost.notifyOutbox)
        assertEquals(NetworkChange(NetworkChangeKind.LOST, null), lost.change)

        // Repeated onLost while already offline is deduplicated.
        val duplicateLost = tracker.onNetworkLost(fallbackNetwork = null, fallbackOnline = false, fallbackTransport = null)
        assertFalse(duplicateLost.online)
        assertNull(duplicateLost.change)

        // Reconnect on ethernet emits AVAILABLE(0) with "ethernet".
        val backOnline = tracker.onNetworkUpdate("net-3", hasInternet = true, transportLabel = "ethernet")
        assertTrue(backOnline.online)
        assertTrue(backOnline.notifyOutbox)
        assertEquals(NetworkChange(NetworkChangeKind.AVAILABLE, "ethernet"), backOnline.change)

        // Loss with fallback already active emits CHANGED(1) instead of LOST.
        val fallbackSwitch = tracker.onNetworkLost(
            fallbackNetwork = "net-4",
            fallbackOnline = true,
            fallbackTransport = "other",
        )
        assertTrue(fallbackSwitch.online)
        assertTrue(fallbackSwitch.notifyOutbox)
        assertEquals(NetworkChange(NetworkChangeKind.CHANGED, "other"), fallbackSwitch.change)

        // Losing NET_CAPABILITY_INTERNET while online emits LOST(2) with null label.
        val noInternet = tracker.onNetworkUpdate("net-4", hasInternet = false, transportLabel = "other")
        assertFalse(noInternet.online)
        assertFalse(noInternet.notifyOutbox)
        assertEquals(NetworkChange(NetworkChangeKind.LOST, null), noInternet.change)
    }

    @Test fun sessionRepositoryForwardsNetworkTransitionsOnlyWhenOpenAndUnsuspended() = runTest(timeout = 5.seconds) {
        val observed = mutableListOf<Pair<NetworkChangeKind, String?>>()
        val driver = object : ClientLifecycleDriver {
            override suspend fun open(): ClientResult<Unit> = ClientResult.Ready(Unit)
            override suspend fun suspend(): ClientResult<Unit> = ClientResult.Ready(Unit)
            override suspend fun appLockRead(): AppLockReading = AppLockReading(AppLockPhase.OPEN, enabled = false, account = "acct-1")
            override fun notifyNetworkChanged(kind: NetworkChangeKind, label: String?) {
                observed += kind to label
            }
        }
        val repo = DefaultClientSessionRepository(driver, io = StandardTestDispatcher(testScheduler))
        var listener: ((NetworkChange) -> Unit)? = null
        val connectivity = object : NetworkConnectivity {
            override fun isOnline(): Boolean = true
            override fun onTransition(l: ((NetworkChange) -> Unit)?) {
                listener = l
            }
        }
        connectivity.onTransition { change -> repo.notifyNetworkChanged(change.kind, change.label) }

        // Closed: ignored without throwing or blocking.
        listener?.invoke(NetworkChange(NetworkChangeKind.AVAILABLE, "wifi"))
        assertTrue(observed.isEmpty())

        // Open and running: forwarded immediately.
        repo.foreground()
        runCurrent()
        listener?.invoke(NetworkChange(NetworkChangeKind.AVAILABLE, "wifi"))
        listener?.invoke(NetworkChange(NetworkChangeKind.CHANGED, "cellular"))
        listener?.invoke(NetworkChange(NetworkChangeKind.LOST, null))
        assertEquals(
            listOf(
                NetworkChangeKind.AVAILABLE to "wifi",
                NetworkChangeKind.CHANGED to "cellular",
                NetworkChangeKind.LOST to null,
            ),
            observed,
        )

        // Suspended: ignored safely.
        repo.background()
        runCurrent()
        listener?.invoke(NetworkChange(NetworkChangeKind.AVAILABLE, "wifi"))
        assertEquals(3, observed.size)

        // Resumed: forwarded again.
        repo.foreground()
        runCurrent()
        listener?.invoke(NetworkChange(NetworkChangeKind.AVAILABLE, "vpn"))
        assertEquals(4, observed.size)
        assertEquals(NetworkChangeKind.AVAILABLE to "vpn", observed.last())
    }
}
