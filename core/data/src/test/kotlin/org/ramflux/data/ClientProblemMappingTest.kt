// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.ramflux.sdk.CoreError
import org.ramflux.sdk.CoreResult
import org.ramflux.sdk.Effect

class ClientProblemMappingTest {
    @Test fun custodySetupInvalidSurfacesAsAVisibleTypedProblem() {
        val problem = CoreError.InvalidArgument(Effect.NONE, "CustodySetupInvalid").appProblem()
        assertEquals(ClientFailureKind.FAILED, problem.kind)
        assertEquals(1, problem.code)
        assertEquals(ClientOutcome.NONE, problem.outcome)
        assertEquals("CustodySetupInvalid", problem.statusName)
        assertEquals(null, problem.check)
    }

    @Test fun wordMismatchKeepsThePositionAndNotAWord() {
        val problem = CoreError.Native(5, Effect.NONE, "CustodyConfirmationFailed", "word_8").appProblem()
        assertEquals("word_8", problem.check)
        assertEquals("CustodyConfirmationFailed", problem.statusName)
        assertFalse(problem.toString().contains("harbor"))
    }

    @Test fun aRefusalCarriesItsNestedFieldTextForMatchingButNeverPrintsIt() {
        val frame = Json.parseToJsonElement(
            """{"code":1,"reason_code":"field_invalid","response":{"ok":false,"error":{"code":"field_invalid","message":"invalid value for profile.description","details":{"cause":"field_invalid"}}}}"""
        ).jsonObject
        val problem = CoreResult.Failure(CoreError.Native(1, Effect.NONE, "field_invalid", "field_invalid"), details = frame).appProblem()
        assertTrue(problem.cause.orEmpty().contains("profile.description"))
        assertFalse(problem.toString().contains("profile.description"))
        assertNull(CoreResult.Failure(CoreError.Native(1, Effect.NONE, "x", "y")).appProblem().cause)
    }
}
