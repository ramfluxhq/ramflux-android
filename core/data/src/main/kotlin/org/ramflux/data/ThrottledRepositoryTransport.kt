// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Semaphore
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
 * Bounds concurrent per-account SDK `Actor` background commands to avoid saturating Core's per-account command mailbox
 * residence budget (`account_command_backpressure`), bypasses the per-account throttle for Core `Reader`, `Supervisor`,
 * attachment transfer, and critical interactive/auth/call/mutation paths, fences non-priority calls cleanly across
 * client lifecycle suspend transitions, and applies bounded retries strictly for allowlisted idempotent read/present
 * methods that fail cleanly with `account_command_backpressure` (`Effect != UNKNOWN`).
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

    @Volatile private var suspending = false
    private val suspendEpoch = MutableStateFlow(0L)

    /** Arms the suspend fence before `client.suspend()`, aborting queued waits and retry delays immediately. */
    fun beginSuspend() {
        suspending = true
        suspendEpoch.update { it + 1L }
    }

    /** Clears the suspend fence before `client.foreground()` / `resume()` so normal calls run immediately. */
    fun endSuspend() {
        suspending = false
    }

    override suspend fun execute(request: CoreRequest): CoreResult<JsonObject> {
        var attempt = 0
        while (true) {
            val result = runWithGate(request.accountId, request.method, request.operationId) {
                inner.execute(request)
            }
            if (!shouldRetry(request.method, request.deadlineUnixMs, result, attempt)) return result
            if (!awaitRetryDelayOrSuspend(retryDelaysMs[attempt])) {
                return CoreResult.Failure(CoreError.Closed(), request.operationId)
            }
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
                val result = runWithGate(request.accountId, request.method, request.operationId) {
                    pendingBody = null
                    inner.executeSecret(currentRequest)
                }
                if (!shouldRetry(request.method, request.deadlineUnixMs, result, attempt)) return result
                // Only non-secret public JSON read bodies can be reconstructed; secret-input bodies never retry.
                val nextBody = request.body.copyPublic(request.method) ?: return result
                pendingBody = nextBody
                if (!awaitRetryDelayOrSuspend(retryDelaysMs[attempt])) {
                    return CoreResult.Failure(CoreError.Closed(), request.operationId)
                }
                attempt++
            }
        } finally {
            pendingBody?.close()
        }
    }

    private suspend inline fun <T> runWithGate(
        accountId: String?,
        method: String,
        operationId: String?,
        block: () -> CoreResult<T>
    ): CoreResult<T> {
        if (isPriorityBypass(accountId, method)) return block()
        if (method == CARD_SESSION_SUSPEND_METHOD) return block()
        if (suspending) return CoreResult.Failure(CoreError.Closed(), operationId)
        if (isNonActorBypass(method)) return block()
        val semaphore = accountPermits.computeIfAbsent(requireNotNull(accountId)) { Semaphore(maxConcurrentPerAccount) }
        if (!acquirePermitOrSuspend(semaphore)) {
            return CoreResult.Failure(CoreError.Closed(), operationId)
        }
        return try {
            if (suspending) CoreResult.Failure(CoreError.Closed(), operationId) else block()
        } finally {
            semaphore.release()
        }
    }

    private suspend fun acquirePermitOrSuspend(semaphore: Semaphore): Boolean {
        val epoch = suspendEpoch.value
        if (suspending) return false
        if (semaphore.tryAcquire()) {
            if (suspending) {
                semaphore.release()
                return false
            }
            return true
        }
        val handedOff = AtomicBoolean(false)
        val permitOwned = AtomicBoolean(false)
        try {
            coroutineScope {
                val suspendJob = launch(start = CoroutineStart.UNDISPATCHED) {
                    suspendEpoch.first { it != epoch }
                }
                val acquireJob = launch(start = CoroutineStart.UNDISPATCHED) {
                    semaphore.acquire()
                    if (suspending || !handedOff.compareAndSet(false, true)) {
                        semaphore.release()
                    } else {
                        permitOwned.set(true)
                    }
                }
                try {
                    select<Unit> {
                        acquireJob.onJoin { }
                        suspendJob.onJoin { }
                    }
                } finally {
                    handedOff.set(true)
                    acquireJob.cancel()
                    suspendJob.cancel()
                }
            }
        } catch (t: Throwable) {
            if (permitOwned.compareAndSet(true, false)) {
                semaphore.release()
            }
            throw t
        }
        if (permitOwned.get()) {
            if (suspending && permitOwned.compareAndSet(true, false)) {
                semaphore.release()
                return false
            }
            return true
        }
        return false
    }

    private suspend fun awaitRetryDelayOrSuspend(delayMs: Long): Boolean {
        val epoch = suspendEpoch.value
        if (suspending) return false
        var completed = false
        coroutineScope {
            val suspendJob = launch(start = CoroutineStart.UNDISPATCHED) {
                suspendEpoch.first { it != epoch }
            }
            val delayJob = launch(start = CoroutineStart.UNDISPATCHED) {
                if (suspending) return@launch
                delayFn(delayMs)
                completed = true
            }
            try {
                select<Unit> {
                    delayJob.onJoin { }
                    suspendJob.onJoin { }
                }
            } finally {
                delayJob.cancel()
                suspendJob.cancel()
            }
        }
        return completed && !suspending && suspendEpoch.value == epoch
    }

    private fun shouldRetry(method: String, deadlineUnixMs: Long, result: CoreResult<*>, attempt: Int): Boolean {
        if (suspending) return false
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
        private const val CARD_SESSION_SUSPEND_METHOD = "card.session.suspend"
        val DEFAULT_RETRY_DELAYS_MS = longArrayOf(150L, 400L)

        val PRIORITY_BYPASS_METHODS: Set<String> = setOf(
            "account.unlock",
            "account.lock",
            "account.passphrase.rotate",
            "account.switch",
            "account.sign_out",
            "account.delete",
            "account.delete_with_recovery",
            "account.remove_local",
            "conversation.send",
            "conversation.reply",
            "conversation.edit",
            "conversation.react",
            "conversation.delete",
            "conversation.archive",
            "conversation.hide",
            "conversation.pin",
            "conversation.purge",
            "conversation.save_to_notepad",
            "conversation.transcribe_voice",
            "message.receipt.read",
            "group.send",
            "group.avatar.set",
            "group.avatar.clear",
            "group.settings.set",
            "group.message.edit",
            "group.message.react",
            "group.message.delete",
            "group.mark_read",
            "group.archive",
            "group.hide",
            "group.pin",
            "group.purge",
            "task.accept",
            "task.decline",
            "task.cancel",
            "grant.approve",
            "grant.deny",
            "card.session.event",
            "card.session.slot",
            "card.session.submit",
            "agent.approval.decide",
            "agent.creation.decide",
            "agent.turn.stop",
            "call.invite",
            "call.answer",
            "call.reject",
            "call.hangup",
            "call.media.open",
            "call.media.set_muted",
            "call.media.set_video",
            "call.media.audio_route",
            "call.media.audio_active",
            "call.media.close",
            "device.pair.approve",
            "device.pair.confirm",
            "device.pair.cancel"
        )

        /**
         * Core `Reader` and `Supervisor` methods (matching `crates/ramflux-sdk/src/bus/method_table.rs`) never enter
         * the per-account `Actor` command mailbox, and explicit user-tapped attachment transfer methods must never
         * queue behind background `group.refresh` / `card.session.open` / `agent.list` Actor work.
         */
        val NON_ACTOR_BYPASS_METHODS: Set<String> = setOf(
            // Core MethodRoute::Reader (local read pool, never touches Account Actor mailbox)
            "a2i.list",
            "account.status",
            "attachment.import.export",
            "attachment.import.read",
            "attachment.import.status",
            "attachment.limits",
            "attachment.transfer.list",
            "bot.list",
            "bus.subscribe",
            "call.list",
            "contact.list",
            "contact.rejected",
            "contact.requests.list",
            "contact.requests.policy.get",
            "contact.verification.status",
            "conversation.directory",
            "conversation.dm.id",
            "conversation.list",
            "conversation.security",
            "device.list",
            "grant.list",
            "grant.list_standing_approvals",
            "group.bans.list",
            "group.history",
            "group.info",
            "group.invite.list",
            "group.join.pending",
            "group.list",
            "group.members",
            "identity.directory",
            "mcp.approval.list",
            "mcp.audit.list",
            "mcp.server.list",
            "mcp.server.refresh",
            "mcp.tool.list",
            "message.franking_evidence",
            "message.read",
            "object.directory",
            "object.get.status",
            "object.list",
            "object.put.status",
            "object.transfer.status",
            "search.index.status",
            "search.query",
            "stream.read",
            "surface.get",
            "surface.list",
            "sync.status.get",
            "task.get",
            "task.list",
            // Core MethodRoute::Supervisor (never touches Account Actor mailbox)
            "account.app_lock.configure",
            "account.app_lock.lifecycle",
            "account.app_lock.lock",
            "account.app_lock.state",
            "account.create",
            "account.delete",
            "account.delete_with_recovery",
            "account.export_agent_credentials",
            "account.list",
            "account.remove_local",
            "account.switch",
            "agent.group.join",
            "agent.group.leave",
            "attachment.transfer.pause",
            "attachment.transfer.resume",
            "call.transport.push_frame",
            "call.transport.push_pcm",
            "call.transport.take_pcm",
            "call.transport.video_status",
            "call.transport.video_submit",
            "call.transport.video_take",
            "daemon.status",
            "daemon.stop",
            "device.pair.join_qr",
            "device.pair.join_qr.cancel",
            "device.pair.join_qr.status",
            "device.unlink_self",
            "diag.export",
            "diag.snapshot",
            "network.changed",
            "node.add",
            "node.confirm",
            "node.list",
            "node.probe",
            "node.remove",
            "node.set_default",
            "node.set_enabled",
            "search.cancel",
            "search.cursor.close",
            "search.index.rebuild.cancel",
            "subscription.open",
            // User-tapped attachment downloads and uploads (never starved behind background Actor calls)
            "attachment.enable",
            "attachment.import.begin",
            "attachment.import.cancel",
            "attachment.import.finish",
            "attachment.prepare.begin",
            "attachment.prepare.cancel",
            "attachment.prepare.chunk",
            "attachment.prepare.finish",
            "attachment.prepare.renew",
            "attachment.prepare.status"
        )

        val IDEMPOTENT_BACKPRESSURE_RETRY_METHODS: Set<String> = setOf(
            "group.history",
            "group.refresh",
            "group.mark_read",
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
            "message.receipt.read",
            "stream.read",
            "task.list",
            "task.get",
            "grant.list",
            "surface.list",
            "card.session.open",
            "card.session.resume",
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

        fun isNonActorBypass(method: String): Boolean =
            method in NON_ACTOR_BYPASS_METHODS || method.startsWith("attachment.prepare.")

        private fun CoreError.isAccountCommandBackpressure(): Boolean =
            statusName == ACCOUNT_COMMAND_BACKPRESSURE || reasonCode == ACCOUNT_COMMAND_BACKPRESSURE
    }
}
