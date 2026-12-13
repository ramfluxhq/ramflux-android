// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AccountCodeAndCredentialTest {
    @Test fun randomAccountCodesAreAlwaysCompleteAndNonTrivial() {
        repeat(200) {
            val code = AccountCode.generateRandom()
            try {
                assertTrue(AccountCode.complete(code))
                assertNull(AccountCode.newCodeRefusal(code))
            } finally {
                code.fill('\u0000')
            }
        }
    }

    @Test fun credentialIdFormatsDisplayNameAndNodeHost() {
        assertEquals(
            "ramflux:Ada@vd2-rf.sylvode.org",
            SystemCredentialStore.credentialId("Ada", "https://vd2-rf.sylvode.org:8443")
        )
        assertEquals(
            "ramflux:account@ramflux",
            SystemCredentialStore.credentialId("   ", null)
        )
    }
}
