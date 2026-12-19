// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.calls

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CallForegroundGateTest {
    @Test
    fun destroyedResetsBothStartingAndForegroundStates() {
        val gate = CallForegroundGate()

        assertTrue(gate.requestStart())
        assertTrue(gate.isActiveOrStarting())
        gate.destroyed()
        assertFalse(gate.isActiveOrStarting())
        assertTrue(gate.requestStart())

        assertFalse(gate.inForeground())
        assertTrue(gate.isActiveOrStarting())
        gate.destroyed()
        assertFalse(gate.isActiveOrStarting())
        assertTrue(gate.requestStart())
    }
}
