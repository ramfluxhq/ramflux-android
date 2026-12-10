// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull
import org.ramflux.sdk.CoreError
import org.ramflux.sdk.CoreResult
import org.ramflux.sdk.Effect

internal fun CoreError.appProblem(): ClientProblem = ClientProblem(
    kind = when {
        code == 3 || this is CoreError.MethodPolicyMismatch -> ClientFailureKind.INCOMPATIBLE
        code == 4 -> ClientFailureKind.UNAVAILABLE
        code == 8 -> ClientFailureKind.STORAGE
        code in setOf(5, 6, 12) -> ClientFailureKind.AUTHORIZATION
        code in setOf(10, 24, 18) -> ClientFailureKind.SHUTDOWN_PENDING
        else -> ClientFailureKind.FAILED
    },
    code = code,
    outcome = when (effect) { Effect.NONE -> ClientOutcome.NONE; Effect.REFUSED -> ClientOutcome.REFUSED; Effect.UNKNOWN -> ClientOutcome.UNKNOWN },
    statusName = statusName,
    check = reasonCode,
)

/** As [CoreError.appProblem], plus the public retry wait and account-code attempts left the SDK attached to the refusal. */
internal fun CoreResult.Failure.appProblem(): ClientProblem =
    error.appProblem().copy(
        retryAfterSecs = (details?.get("retry_after_secs") as? JsonPrimitive)?.longOrNull,
        codeAttemptsLeft = (details?.get("code_attempts_left") as? JsonPrimitive)?.longOrNull,
        cause = details?.let(::causeText),
    )

/**
 * The refusal's `field`, `cause` and `message` texts wherever the error frame nests them (at most four levels deep),
 * joined and bounded to 1024 characters; null when there are none.
 */
private fun causeText(details: JsonObject): String? {
    val found = ArrayList<String>()
    fun walk(node: JsonObject, depth: Int) {
        if (depth > 4) return
        for ((key, value) in node) {
            when {
                value is JsonObject -> walk(value, depth + 1)
                key in CAUSE_KEYS && value is JsonPrimitive && value.isString && value.content.isNotEmpty() -> found.add(value.content.take(256))
            }
        }
    }
    walk(details, 0)
    return found.joinToString(" ").take(1024).takeIf { it.isNotEmpty() }
}

private val CAUSE_KEYS = setOf("field", "cause", "message")
