// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.chat

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class MediaTransferServiceControllerTest {
    /** [reportAtOnce] plays a service whose `onStartCommand` runs before the queue can go idle again. */
    private class FakeHost(var refuse: Boolean = false, val reportAtOnce: Boolean = true) : MediaTransferServiceController.Host {
        val gate = ForegroundGate()
        val calls = mutableListOf<String>()

        override fun declared() = true

        override fun startForeground() {
            calls += "start"
            // BackgroundServiceStartNotAllowedException and ForegroundServiceStartNotAllowedException extend it.
            if (refuse) throw IllegalStateException("Not allowed to start service: app is in background")
            if (reportAtOnce && gate.inForeground()) calls += "self-stop"
        }

        override fun stop() {
            calls += "stop"
        }
    }

    private fun TestScope.eager() = CoroutineScope(backgroundScope.coroutineContext + UnconfinedTestDispatcher(testScheduler))

    @Test
    fun app_start_with_no_transfers_touches_no_service() = runTest {
        val host = FakeHost()
        val active = MutableStateFlow(false)
        MediaTransferServiceController(active, host, host.gate).start(eager())

        assertEquals(emptyList<String>(), host.calls)

        active.value = true
        active.value = false
        assertEquals(listOf("start", "stop"), host.calls)
    }

    @Test
    fun a_refused_start_does_not_throw_and_sends_no_stop() = runTest {
        val host = FakeHost(refuse = true)
        val active = MutableStateFlow(false)
        MediaTransferServiceController(active, host, host.gate).start(eager())

        active.value = true
        active.value = false
        assertEquals(listOf("start"), host.calls)

        // The next transfer tries again.
        host.refuse = false
        active.value = true
        assertEquals(listOf("start", "start"), host.calls)
    }

    @Test
    fun idle_before_the_service_is_in_the_foreground_holds_the_stop_until_it_is() = runTest {
        val host = FakeHost(reportAtOnce = false)
        val active = MutableStateFlow(false)
        MediaTransferServiceController(active, host, host.gate).start(eager())

        active.value = true
        active.value = false
        // No stopService before onStartCommand called startForeground.
        assertEquals(listOf("start"), host.calls)

        // The service reports after startForeground and stops itself, once.
        assertTrue(host.gate.inForeground())
        assertEquals(listOf("start"), host.calls)

        // Nothing is left to stop, and the next transfer starts the service again.
        active.value = true
        assertEquals(listOf("start", "start"), host.calls)
        assertFalse(host.gate.inForeground())
        active.value = false
        assertEquals(listOf("start", "start", "stop"), host.calls)
    }

    @Test
    fun active_again_before_the_report_keeps_the_service_and_starts_no_second_one() = runTest {
        val host = FakeHost(reportAtOnce = false)
        val active = MutableStateFlow(false)
        MediaTransferServiceController(active, host, host.gate).start(eager())

        active.value = true
        active.value = false
        active.value = true
        assertFalse(host.gate.inForeground())
        active.value = false
        assertEquals(listOf("start", "stop"), host.calls)
    }
}
