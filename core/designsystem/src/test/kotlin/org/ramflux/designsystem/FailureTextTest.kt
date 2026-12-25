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

    @Test fun accountCommandBackpressureMapsToSyncBusyWhileUnknownErrorsKeepGenericCopy() {
        val syncBusy = uiText(R.string.failure_sync_busy)
        // Positive controls: matches via statusName or check/reason token.
        assertEquals(syncBusy, failureSentence(15, "account_command_backpressure", null))
        assertEquals(syncBusy, failureSentence(15, "RateLimited", "account_command_backpressure"))
        assertEquals(syncBusy, failureSentence(15, "account_command_backpressure", "account_command_backpressure"))
        assertEquals(syncBusy, failureText(R.string.failure_generic, 15, "account_command_backpressure", null))

        // Negative control: unrelated / unknown errors still map to the generic failure copy.
        assertEquals(uiText(R.string.failure_generic), failureSentence(13, "Internal", "unexpected_fault"))
        assertEquals(uiText(R.string.failure_generic), failureSentence(15, "RateLimited", "lookup_rate_limited"))
    }

    @Test fun primaryRequiredMapsToPrimaryDeviceCopyAcrossCasesWhileNonPrimaryRefusalStaysGeneric() {
        val primaryCopy = uiText(R.string.failure_primary_required)
        assertEquals(primaryCopy, failureSentence(5, "PrimaryRequired", "PrimaryRequired"))
        assertEquals(primaryCopy, failureSentence(5, "AuthFailed", "primary_required"))
        assertEquals(primaryCopy, failureText(R.string.failure_generic, 5, "PrimaryRequired", null))
        assertEquals(uiText(R.string.failure_generic), failureSentence(5, "AuthFailed", "device_revoked"))
    }
}
