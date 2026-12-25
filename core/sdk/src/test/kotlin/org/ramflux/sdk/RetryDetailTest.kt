// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.sdk

import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RetryDetailTest {
    private fun secretFailure(body: String) = ReplyCodec.decodeSecret(
        NativeReply(0, """{"code":31,"effects":"none","response":{"body":$body,"error":{"code":"UnlockRetryLater","reason_code":"unlock_retry_later"}}}""".toByteArray()),
        null,
    ) as CoreResult.Failure

    @Test fun aSecretRefusalKeepsOnlyThePublicWait() {
        val failure = secretFailure("""{"reason_code":"unlock_retry_later","retry_after_ms":240000}""")
        assertEquals("UnlockRetryLater", failure.error.statusName)
        assertEquals(240L, failure.details!!["retry_after_secs"]!!.jsonPrimitive.long)
        assertEquals(setOf("retry_after_secs"), failure.details!!.keys)
    }

    @Test fun aWrongCodeKeepsTheAttemptsLeftBeforeExhaustion() {
        val failure = secretFailure("""{"reason_code":"wrong_passphrase","code_attempts_before_exhausted":3}""")
        assertEquals(3L, failure.details!!["code_attempts_left"]!!.jsonPrimitive.long)
        assertEquals(setOf("code_attempts_left"), failure.details!!.keys)
        assertEquals(0L, secretFailure("""{"code_attempts_before_exhausted":0}""").details!!["code_attempts_left"]!!.jsonPrimitive.long)
        assertNull(secretFailure("""{"code_attempts_before_exhausted":"3"}""").details)
        assertNull(secretFailure("""{"code_attempts_before_exhausted":-1}""").details)
    }

    @Test fun aRefusalWithoutAWaitHasNoDetails() {
        assertNull(secretFailure("""{"reason_code":"unlock_attempts_exhausted"}""").details)
        assertNull(secretFailure("null").details)
        assertNull(secretFailure("""{"retry_after_ms":"240000"}""").details)
    }

    @Test fun accountCommandBackpressureNormalizesUnknownEffectToNoneWhileNonBackpressurePreservesUnknown() {
        val bpDirect = ReplyCodec.decode(
            NativeReply(15, """{"code":15,"name":"RateLimited","reason_code":"account_command_backpressure","effects":"unknown"}""".toByteArray()),
            "op-bp-1",
        ) as CoreResult.Failure
        assertEquals(Effect.NONE, bpDirect.error.effect)

        val bpSecret = ReplyCodec.decodeSecret(
            NativeReply(0, """{"code":15,"effects":"unknown","response":{"error":{"name":"RateLimited","reason_code":"account_command_backpressure"}}}""".toByteArray()),
            "op-bp-2",
        ) as CoreResult.Failure
        assertEquals(Effect.NONE, bpSecret.error.effect)

        // Negative control: unrelated errors with effects:"unknown" preserve Effect.UNKNOWN.
        val unknownInternal = ReplyCodec.decode(
            NativeReply(16, """{"code":16,"name":"Internal","reason_code":"internal_error","effects":"unknown"}""".toByteArray()),
            "op-int-1",
        ) as CoreResult.Failure
        assertEquals(Effect.UNKNOWN, unknownInternal.error.effect)
    }
}
