// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.sdk

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class AndroidCoreHostPinTest {
    @Test fun defaultPushCentrePinSetsEnvWithoutOverwritingExistingValues() {
        val calls = mutableListOf<Triple<String, String, Boolean>>()
        AndroidCoreHost.installDefaultPushCentrePin { name, value, overwrite ->
            calls += Triple(name, value, overwrite)
        }
        assertEquals(2, calls.size)
        assertEquals("RAMFLUX_PUSH_CENTRE_ID", calls[0].first)
        assertEquals("rfc-prod", calls[0].second)
        assertFalse(calls[0].third)
        assertEquals("RAMFLUX_PUSH_KEYSET_VERIFY_KEYS", calls[1].first)
        assertEquals("ks-2026-12:XRIQVxgw0gXQu4Mxg7UhRHAZP5Wa-FyzPY2X0OTP5qE", calls[1].second)
        assertFalse(calls[1].third)
    }
}
