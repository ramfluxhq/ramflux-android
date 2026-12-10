// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.designsystem

import org.junit.Assert.assertEquals
import org.junit.Test
import org.ramflux.core.designsystem.R

class FailureTextTest {
    @Test fun aRefusedCredentialInputReadsAsTypedWordsWhetherItArrivesAsReasonOrStatus() {
        val words = uiText(R.string.failure_credential_input_refused)
        assertEquals(words, failureSentence(1, "InvalidArgument", "credential_input_refused"))
        assertEquals(words, failureSentence(1, "credential_input_refused", null))
        assertEquals(words, failureText(R.string.failure_generic, 1, null, "credential_input_refused"))
    }
}
