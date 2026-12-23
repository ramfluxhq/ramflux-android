// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data

import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.JsonObject
import org.ramflux.sdk.CoreError
import org.ramflux.sdk.CoreRequest
import org.ramflux.sdk.CoreResult
import org.ramflux.sdk.CoreUpdate
import org.ramflux.sdk.Effect
import org.ramflux.sdk.SecretBody
import org.ramflux.sdk.SecretBytes
import org.ramflux.sdk.SecretReply
import org.ramflux.sdk.SecretRequest
import org.ramflux.sdk.SessionChangedEvent
import org.ramflux.sdk.SubscriptionFilter
import org.ramflux.sdk.UsernamePrepared

/**
 * Bounds concurrent per-account SDK read/background commands to avoid saturating Core's per-account command mailbox
 * residence budget (`account_command_backpressure`), keeps critical interactive/auth/call/mutation paths unblocked,
 * and applies bounded retries strictly for allowlisted idempotent read/present methods that fail cleanly with
 * `account_command_backpressure` (`Effect != UNKNOWN`).
 */
internal class ThrottledRepositoryTransport(
    private val inner: RepositoryTransport,
    private val maxConcurrentPerAccount: Int = DEFAULT_MAX_CONCURRENT_PER_ACCOUNT,
    private val retryDelaysMs: LongArray = DEFAULT_RETRY_DELAYS_MS,
    private val delayFn: suspend (Long) -> Unit = { delay(it) },
    private val clock: () -> Long = System::currentTimeMillis
) : RepositoryTransport {
    init {
        require(maxConcurrentPerAccount >= 1) { "maxConcurrentPerAccount must be >= 1" }
    }

    private val accountPermits = ConcurrentHashMap<String, Semaphore>()

    override suspend fun execute(request: CoreRequest): CoreResult<JsonObject> {
        var attempt = 0
        while (true) {
            val result = runWithGate(request.accountId, request.method) {
                inner.execute(request)
            }
            if (!shouldRetry(request.method, request.deadlineUnixMs, result, attempt)) return result
            delayFn(retryDelaysMs[attempt])
            attempt++
        }
    }

    override suspend fun executeSecret(request: SecretRequest): CoreResult<SecretReply> {
        var pendingBody: SecretBody? = request.body
        try {
            var attempt = 0
            while (true) {
                val currentBody = requireNotNull(pendingBody)
                val currentRequest = if (attempt == 0) {
                    request
                } else {
                    SecretRequest(
                        request.method,
                        request.sdkApi,
                        request.accountId,
                        request.operationId,
                        currentBody,
                        request.deadlineUnixMs
                    )
                }
                val result = runWithGate(request.accountId, request.method) {
                    pendingBody = null
                    inner.executeSecret(currentRequest)
                }
                if (!shouldRetry(request.method, request.deadlineUnixMs, result, attempt)) return result
                // Only non-secret public JSON read bodies can be reconstructed; secret-input bodies never retry.
                val nextBody = request.body.copyPublic(request.method) ?: return result
                pendingBody = nextBody
                delayFn(retryDelaysMs[attempt])
                attempt++
            }
        } finally {
            pendingBody?.close()
        }
    }

    private suspend inline fun <T> runWithGate(accountId: String?, method: String, block: () -> T): T {
        if (isPriorityBypass(accountId, method)) return block()
        val semaphore = accountPermits.computeIfAbsent(requireNotNull(accountId)) { Semaphore(maxConcurrentPerAccount) }
        return semaphore.withPermit { block() }
    }

    private fun shouldRetry(method: String, deadlineUnixMs: Long, result: CoreResult<*>, attempt: Int): Boolean {
        if (attempt >= retryDelaysMs.size) return false
        if (method !in IDEMPOTENT_BACKPRESSURE_RETRY_METHODS) return false
        if (result !is CoreResult.Failure) return false
        val error = result.error
        if (error.effect == Effect.UNKNOWN) return false
        if (!error.isAccountCommandBackpressure()) return false
        if (deadlineUnixMs > 0L && clock() + retryDelaysMs[attempt] >= deadlineUnixMs) return false
        return true
    }

    override fun updates(filter: SubscriptionFilter): Flow<CoreUpdate> = inner.updates(filter)

    override suspend fun resetEvents(generation: ULong): CoreResult<JsonObject> = inner.resetEvents(generation)

    override suspend fun <T> withAttendedCode(account: String, answer: suspend () -> CharArray?, body: suspend () -> T): T =
        inner.withAttendedCode(account, answer, body)

    override suspend fun <T> withAttendedCredential(account: String?, answer: suspend (Int) -> CharArray?, body: suspend () -> T): T =
        inner.withAttendedCredential(account, answer, body)

    override suspend fun <T> unattended(account: String?, body: suspend () -> T): T = inner.unattended(account, body)

    override fun subscriptionTerminations(): Flow<String> = inner.subscriptionTerminations()

    override fun sessionChanges(): Flow<SessionChangedEvent> = inner.sessionChanges()

    override fun resubscribeAfterUnlock(account: String) = inner.resubscribeAfterUnlock(account)

    override suspend fun prepareUsernameChange(
        request: SecretRequest,
        change: JsonObject,
        phrase: SecretBytes
    ): CoreResult<UsernamePrepared> = inner.prepareUsernameChange(request, change, phrase)

    override fun cardRuntimeAvailable(): Boolean = inner.cardRuntimeAvailable()

    override fun mediaCapture(mediaToken: Long, ioGeneration: Long, pcm: ShortArray, samples: Int): Int =
        inner.mediaCapture(mediaToken, ioGeneration, pcm, samples)

    override fun mediaRender(mediaToken: Long, ioGeneration: Long, pcm: ShortArray, samples: Int): Int =
        inner.mediaRender(mediaToken, ioGeneration, pcm, samples)

    override fun videoSubmit(
        account: ByteArray,
        callId: ByteArray,
        frameId: Long,
        ptsUs: Long,
        trackRevision: Int,
        configRevision: Int,
        rotation: Int,
        flags: Int,
        au: ByteArray,
        auLen: Int
    ): Int = inner.videoSubmit(account, callId, frameId, ptsUs, trackRevision, configRevision, rotation, flags, au, auLen)

    override fun videoTake(account: ByteArray, callId: ByteArray, metaOut: LongArray, auOut: ByteArray): Int =
        inner.videoTake(account, callId, metaOut, auOut)

    override fun videoStatus(account: ByteArray, callId: ByteArray, statusOut: IntArray): Int =
        inner.videoStatus(account, callId, statusOut)

    internal companion object {
        const val DEFAULT_MAX_CONCURRENT_PER_ACCOUNT = 3
        const val ACCOUNT_COMMAND_BACKPRESSURE = "account_command_backpressure"
        val DEFAULT_RETRY_DELAYS_MS = longArrayOf(150L, 400L)

        val PRIORITY_BYPASS_METHODS: Set<String> = setOf(
            "account.unlock",
            "account.lock",
            "account.switch",
            "account.sign_out",
            "account.delete",
            "account.remove_local",
            "conversation.send",
            "conversation.reply",
            "conversation.edit",
            "conversation.react",
            "conversation.delete",
            "group.send",
            "group.message.edit",
            "group.message.react",
            "group.message.delete",
            "task.accept",
            "task.decline",
            "task.cancel",
            "grant.approve",
            "grant.deny",
            "card.session.event",
            "card.session.slot",
            "card.session.submit",
            "agent.creation.decide",
            "agent.turn.stop",
            "device.pair.approve",
            "device.pair.confirm",
            "device.pair.cancel"
        )

        val IDEMPOTENT_BACKPRESSURE_RETRY_METHODS: Set<String> = setOf(
            "group.history",
            "group.refresh",
            "group.list",
            "group.info",
            "group.members",
            "group.avatar.get",
            "group.join.pending",
            "group.bans.list",
            "group.invite.list",
            "group.requests.list",
            "agent.list",
            "agent.get",
            "agent.watch",
            "agent.operation.get",
            "conversation.directory",
            "conversation.list",
            "conversation.security",
            "message.read",
            "message.list",
            "stream.read",
            "task.list",
            "task.get",
            "grant.list",
            "surface.list",
            "card.session.present",
            "card.session.update",
            "contact.list",
            "contact.avatar.get",
            "profile.avatar.get",
            "device.list"
        )

        fun isPriorityBypass(accountId: String?, method: String): Boolean {
            if (accountId == null) return true
            if (method.startsWith("account.app_lock.")) return true
            if (method.startsWith("call.")) return true
            return method in PRIORITY_BYPASS_METHODS
        }

        private fun CoreError.isAccountCommandBackpressure(): Boolean =
            statusName == ACCOUNT_COMMAND_BACKPRESSURE || reasonCode == ACCOUNT_COMMAND_BACKPRESSURE
    }
}
