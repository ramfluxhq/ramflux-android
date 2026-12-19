// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.sdk

import kotlinx.coroutines.*
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** All native handle access is serialized; the shared supervisor owns business execution. */
class CoreClient internal constructor(
    private val native: NativeCore,
    private val core: Long,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    val capabilities: CoreCapabilities? = null,
) {
    private val guard = Mutex()
    private val shutdown = Mutex()
    private val eventLane = Mutex()
    private var closeResult: CoreResult<JsonObject>? = null
    private var eventJob: Job? = null
    @Volatile private var closing = false
    private var freed = false
    private val operations = OperationHandles()
    private val attendedRunning = AtomicBoolean(false)
    private val pendingRelease = OperationHandles()
    private val generationState = MutableStateFlow(0uL)
    val subscriptionGeneration: StateFlow<ULong> = generationState.asStateFlow()
    private val cleanupState = MutableStateFlow<CoreError?>(null)
    /** A bounded cleanup failure stays visible, and its handle stays owned until retry or close. */
    val cleanupFailure: StateFlow<CoreError?> = cleanupState.asStateFlow()

    /**
     * The only public event entry point: every collector shares one native subscription, with
     * per-collector back-pressure and automatic resync. The hub's pump holds no job while idle and
     * ends with the native stream when the client closes.
     */
    val events: EventHub = EventHub(::updates, ::resetEventsAfterSnapshot, CoroutineScope(SupervisorJob() + io), closing = { guard.withLock { closing } })

    suspend fun execute(request: CoreRequest): CoreResult<JsonObject> {
        val policy = SdkMethodPolicy.methods[request.method]
        if (request.method in SUBSCRIPTION_METHODS || policy?.confidential == true) {
            return CoreResult.Failure(CoreError.InvalidArgument(Effect.NONE), request.operationId)
        }
        if (policy == null) return CoreResult.Failure(CoreError.UnsupportedVersion(Effect.NONE), request.operationId)
        return perform(request.method, request.operationId, request.deadlineUnixMs,
            encode = { deadline ->
                require(BoundedJson.accepts(request.body))
                encodeRequest(request, deadline)
            }, decode = { ReplyCodec.decodeCompletion(it, request.operationId) })
    }

    suspend fun executeSecret(request: SecretRequest): CoreResult<SecretReply> = try {
        if (request.method in SUBSCRIPTION_METHODS) CoreResult.Failure(CoreError.InvalidArgument(Effect.NONE), request.operationId)
        else if (SdkMethodPolicy.methods[request.method] == null) CoreResult.Failure(CoreError.UnsupportedVersion(Effect.NONE), request.operationId)
        else perform(request.method, request.operationId, request.deadlineUnixMs,
            encode = { deadline -> request.body.storage.useOnce { body -> encodeSecret(request, body, deadline) } },
            decode = { ReplyCodec.decodeSecret(it, request.operationId) })
    } finally { request.body.close() }

    /**
     * Runs [body] with the attended account-code callback registered for this client, answering only the core prompts
     * of [account]. A request from the core calls [answer] (the code, or null to refuse) and hands its bytes back; a
     * request that waits longer than [ATTENDED_ANSWER_MS] is refused. The callback is registered only around [body]. It
     * is answered with null before the provider is cleared, so clearing never waits for the bound. [answer] runs in the
     * caller's context. Only one attended request runs per client: a second one throws [AttendedCodeBusyException]
     * before [body] starts.
     */
    suspend fun <T> withAttendedCode(account: String, answer: suspend () -> CharArray?, body: suspend () -> T): T =
        withAttendedCredential(account, { _ -> answer() }, body)

    /**
     * Runs [body] with the attended credential callback registered for [account] (or [RECOVERY_ACCOUNT_DELETE_SENTINEL]
     * when [account] is null for `account.delete_with_recovery`). [answer] receives the native action code
     * ([AttendedCredentialAction.UNLOCK], [AttendedCredentialAction.SETUP], or [AttendedCredentialAction.PHRASE]).
     */
    suspend fun <T> withAttendedCredential(
        account: String?,
        answer: suspend (Int) -> CharArray?,
        body: suspend () -> T,
    ): T {
        if (!attendedRunning.compareAndSet(false, true)) throw AttendedCodeBusyException()
        try {
            return runAttendedCredential(account ?: RECOVERY_ACCOUNT_DELETE_SENTINEL, answer, body)
        } finally {
            attendedRunning.set(false)
        }
    }

    private suspend fun <T> runAttendedCredential(
        account: String,
        answer: suspend (Int) -> CharArray?,
        body: suspend () -> T,
    ): T = coroutineScope {
        val scope = this
        val registered = guard.withLock { !closing && native.setCredentialProvider(core, true, account) == 0 }
        if (!registered) return@coroutineScope body()
        val answering = AtomicReference<Job?>(null)
        AttendedCredentialBridge.listen(core) { action ->
            answering.set(
                scope.launch {
                    // A failing host answer is a refusal, never a failure of the call that waits for it.
                    val secret = try {
                        withTimeoutOrNull(ATTENDED_ANSWER_MS) { answer(action) }
                    } catch (failure: CancellationException) {
                        throw failure
                    } catch (_: Exception) {
                        null
                    }
                    val bytes = secret?.let { runCatching { SecretBytes.utf8Of(it) }.getOrNull() }
                    if (bytes == null) {
                        native.credentialReply(core, null)
                    } else {
                        bytes.useOnce { native.credentialReply(core, it) }
                        bytes.close()
                    }
                }
            )
        }
        try {
            body()
        } finally {
            withContext(NonCancellable + io) {
                // Stop the sheet, then answer a waiting request with a refusal: clearing waits for an active callback.
                AttendedCredentialBridge.unlisten(core)
                answering.getAndSet(null)?.cancel()
                native.credentialReply(core, null)
                guard.withLock { if (!closing) native.setCredentialProvider(core, false, null) }
            }
        }
    }

    /**
     * Username change, first half: `username.mutate` phase prepare. When the reply names a draft, the phone signs it with
     * [phrase] through `ramflux_v2_username_authorize`, with the prepare's own operation as `request_id` and [change]
     * (the request's `change`) as `expected_change`. The operation is released once authorize has returned, on every
     * path. [phrase] is erased by this call.
     */
    suspend fun prepareUsernameChange(request: SecretRequest, change: JsonObject, phrase: SecretBytes): CoreResult<UsernamePrepared> {
        val held = LongArray(1)
        try {
            val prepared = try {
                perform(request.method, request.operationId, request.deadlineUnixMs,
                    encode = { deadline -> request.body.storage.useOnce { body -> encodeSecret(request, body, deadline) } },
                    decode = { ReplyCodec.decodeSecret(it, request.operationId) }, hold = held)
            } finally { request.body.close() }
            val reply = when (prepared) {
                is CoreResult.Failure -> return CoreResult.Failure(prepared.error, prepared.operationId, prepared.details)
                is CoreResult.Success -> prepared.value
            }
            val accountId = request.accountId ?: return CoreResult.Failure(CoreError.InvalidArgument(Effect.NONE), request.operationId)
            val operation = held[0]
            val replyBytes = reply.useOnce { raw -> raw.copyOf() }
            try {
                val parser = ByteJson(replyBytes)
                val draft = parser.field(parser.parse(), "draft")?.takeIf { it.kind != 110 }
                    ?: return CoreResult.Success(UsernamePrepared.NoChange(SecretReply(SecretBytes.take(replyBytes.copyOf()))))
                val draftRaw = parser.copy(draft)
                return authorizeUsernameDraft(accountId, request.operationId, operation, draftRaw, change, phrase)
            } catch (_: IllegalArgumentException) {
                return CoreResult.Failure(CoreError.InvalidResponse(Effect.NONE), request.operationId)
            } finally {
                replyBytes.fill(0)
            }
        } finally {
            phrase.close()
            if (held[0] != 0L) withContext(NonCancellable) { releaseOperation(held[0]) }
        }
    }

    private suspend fun authorizeUsernameDraft(
        accountId: String, operationId: String?, operation: Long, draftRaw: ByteArray, change: JsonObject, phrase: SecretBytes,
    ): CoreResult<UsernamePrepared> = withContext(io + NonCancellable) {
        val head = "{\"account_id\":${JsonPrimitive(accountId)},\"request_id\":$operation,\"draft\":".toByteArray()
        val tail = ",\"expected_change\":$change}".toByteArray()
        val publicRequest = ByteArray(head.size + draftRaw.size + tail.size)
        head.copyInto(publicRequest)
        draftRaw.copyInto(publicRequest, head.size)
        tail.copyInto(publicRequest, head.size + draftRaw.size)
        head.fill(0)
        tail.fill(0)
        try {
            val authorized = guard.withLock {
                if (closing) null else phrase.useOnce { words -> native.usernameAuthorize(core, publicRequest, words) }
            } ?: return@withContext CoreResult.Failure(CoreError.Closed(), operationId)
            // The operation id is read before decodeAuthorize erases the signed bytes.
            val signedId = if (authorized.code == 0) signedOperationId(authorized.body) else null
            when (val decoded = ReplyCodec.decodeAuthorize(authorized, operationId)) {
                is CoreResult.Failure -> CoreResult.Failure(decoded.error, decoded.operationId, decoded.details)
                is CoreResult.Success -> CoreResult.Success(UsernamePrepared.Signed(signedId, decoded.value))
            }
        } finally {
            publicRequest.fill(0)
        }
    }

    /** `operation.body.operation_id` of a signed draft, or null when the signed JSON does not name one. */
    private fun signedOperationId(signed: ByteArray): String? = try {
        val parser = ByteJson(signed)
        val operation = parser.field(parser.parse(), "operation")
        val body = operation?.let { parser.field(it, "body") }
        val id = body?.let { parser.field(it, "operation_id") }?.takeIf { it.kind == 34 }
        if (id == null) null else {
            val chars = parser.chars(id)
            try { String(chars) } finally { chars.fill('\u0000') }
        }
    } catch (_: IllegalArgumentException) {
        null
    }

    /**
     * [hold]: on success the caller takes the still-admitted C ABI operation (`hold[0]`) and releases it itself, after
     * it has used the operation as a `request_id`. Failures release it as usual.
     */
    private suspend fun <T> perform(
        method: String, operationId: String?, deadlineUnixMs: Long,
        encode: (Long) -> ByteArray, decode: (NativeReply) -> CoreResult<T>, hold: LongArray? = null,
    ): CoreResult<T> {
        var unreturned: java.io.Closeable? = null
        try {
            var held = false
            val result = withContext(io) {
                val caller = currentCoroutineContext()
                caller.ensureActive()
                var operation = 0L
                val deadline = deadlineUnixMs.takeIf { it > 0 } ?: (System.currentTimeMillis() + REQUEST_TIMEOUT_MS)
                try {
                    val admission = withContext(NonCancellable) {
                        guard.withLock {
                            caller.ensureActive()
                            when {
                                closing -> CoreResult.Failure(CoreError.Closed(), operationId)
                                capabilities != null && method !in capabilities.methods -> CoreResult.Failure(CoreError.UnsupportedVersion(Effect.NONE), operationId)
                                else -> {
                                    val bytes = encode(deadline)
                                    require(bytes.size <= MAX_FRAME)
                                    val ownership = LongArray(1)
                                    val reply = try { native.submit(core, bytes, ownership) } finally {
                                        bytes.fill(0)
                                        operation = ownership[0]
                                        if (operation != 0L) operations.add(operation)
                                    }
                                    if (reply.code != 0 || operation == 0L) ReplyCodec.submitRefusal(reply, operationId)
                                    else { reply.body.fill(0); null }
                                }
                            }
                        }
                    }
                    if (admission != null) {
                        // Debug builds only (no trace is installed otherwise): refusals before the SDK answered.
                        ReplyCodec.debugTrace?.event("sdk.refused.${admission.error.code}.${admission.error.javaClass.simpleName} method=$method")
                        return@withContext admission
                    }
                    var pause = 10L
                    var terminal: CoreResult<T>? = null
                    while (terminal == null) {
                        caller.ensureActive()
                        val reply = guard.withLock { if (closing) null else native.operationPoll(core, operation) }
                            ?: return@withContext CoreResult.Failure(CoreError.Closed(Effect.UNKNOWN), operationId)
                        if (reply.code != PENDING) {
                            terminal = decode(reply).also { decoded ->
                                if (decoded is CoreResult.Success && decoded.value is java.io.Closeable) unreturned = decoded.value
                                // Debug builds only: names the method of a failure the decoder traced just before.
                                if (decoded is CoreResult.Failure) ReplyCodec.debugTrace?.event("sdk.failed.method=$method")
                            }
                            continue
                        }
                        reply.body.fill(0)
                        if (System.currentTimeMillis() >= deadline) {
                            ReplyCodec.debugTrace?.event("sdk.deadline method=$method")
                            return@withContext CoreResult.Failure(CoreError.Native(10, Effect.UNKNOWN), operationId)
                        }
                        delay(pause); pause = (pause * 2).coerceAtMost(100)
                    }
                    if (hold != null && terminal is CoreResult.Success<*> && operation != 0L) {
                        hold[0] = operation
                        held = true
                    }
                    terminal
                } catch (_: IllegalArgumentException) {
                    CoreResult.Failure(CoreError.InvalidArgument(Effect.NONE), operationId)
                } catch (_: CancellationException) {
                    throw CoreCancellation(operationId)
                } finally {
                    if (operation != 0L && !held) withContext(NonCancellable) { releaseOperation(operation) }
                }
            }
            currentCoroutineContext().ensureActive()
            unreturned = null
            return result
        } finally { unreturned?.close() }
    }

    /** Cancel + release are retried with bounded backoff. A failed handle is never forgotten. */
    private suspend fun releaseOperation(operation: Long): CoreError? {
        var last = 0
        for (attempt in 0 until CLEANUP_ATTEMPTS) {
            val code = guard.withLock {
                if (freed || operation !in operations) return null
                val cancelled = native.operationCancel(core, operation)
                val released = if (cancelled == 0) native.operationRelease(core, operation) else cancelled
                if (released == 0) { operations.remove(operation); pendingRelease.remove(operation) }
                else pendingRelease.add(operation)
                released
            }
            if (code == 0) {
                guard.withLock { if (pendingRelease.isEmpty()) cleanupState.value = null }
                return null
            }
            last = code
            if (attempt + 1 < CLEANUP_ATTEMPTS) delay((10L shl attempt).coerceAtMost(100))
        }
        return CoreError.CleanupPending(last).also { cleanupState.value = it }
    }

    private suspend fun reapCleanup(): CoreError? {
        val pending = guard.withLock { pendingRelease.toList() }
        for (operation in pending) releaseOperation(operation)?.let { return it }
        return null
    }

    /**
     * The raw native subscription: one collector at a time; the producer joins cancellation cleanup
     * before yielding ownership to another collector. Only [events] uses it.
     */
    internal fun updates(filter: SubscriptionFilter): Flow<CoreUpdate> = callbackFlow {
        eventLane.lock()
        var pump: Job? = null
        try {
            val previous = guard.withLock { eventJob }
            previous?.join()
            val unresolved = withContext(io + NonCancellable) { reapCleanup() }
            if (unresolved != null) { send(CoreUpdate.Failure(unresolved)); close(); return@callbackFlow }
            pump = launch(io, start = CoroutineStart.LAZY) {
                var subscription = 0L
                try {
                    val request = subscriptionRequest(filter, System.currentTimeMillis() + REQUEST_TIMEOUT_MS)
                    val admission = guard.withLock {
                        if (closing) CoreError.Closed() else {
                                require(BoundedJson.accepts(filter.body))
                                val bytes = encodeRequest(request)
                                val ownership = LongArray(1)
                                val reply = try { native.submit(core, bytes, ownership) } finally {
                                    bytes.fill(0)
                                    subscription = ownership[0]
                                    if (subscription != 0L) operations.add(subscription)
                                }
                                if (reply.code != 0 || subscription == 0L) ReplyCodec.submitRefusal(reply).error
                                else { reply.body.fill(0); null }
                        }
                    }
                    if (admission != null) { send(CoreUpdate.Failure(admission)); return@launch }
                    var ready = false
                    var pause = 10L
                    while (!ready && isActive) {
                        val completion = guard.withLock { if (closing) null else native.operationPoll(core, subscription) } ?: return@launch
                        if (completion.code == PENDING) {
                            completion.body.fill(0)
                            // The SDK clears prior buffered frames on successful reopen. Keep
                            // current-generation frames queued until the open result is adopted.
                            if (System.currentTimeMillis() >= request.deadlineUnixMs) {
                                send(CoreUpdate.Failure(CoreError.Native(10, Effect.UNKNOWN))); return@launch
                            }
                            delay(pause); pause = (pause * 2).coerceAtMost(100)
                        } else {
                            val expectedGeneration = ReplyCodec.eventGeneration(completion.body)
                            when (val opened = ReplyCodec.decodeCompletion(completion, null)) {
                            is CoreResult.Success -> {
                                val tokenText = (opened.value["subscription_generation"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                                if (expectedGeneration == null || expectedGeneration == 0uL || tokenText != expectedGeneration.toString()) {
                                    send(CoreUpdate.Failure(CoreError.InvalidResponse())); return@launch
                                }
                                generationState.value = expectedGeneration
                                ready = true
                            }
                            is CoreResult.Failure -> { send(CoreUpdate.Failure(opened.error)); return@launch }
                            }
                        }
                    }
                    pause = 10
                    while (isActive) {
                        val reply = guard.withLock { if (closing) null else native.eventPoll(core) } ?: break
                        when (reply.code) {
                            PENDING -> { reply.body.fill(0); delay(pause); pause = (pause * 2).coerceAtMost(100) }
                            RESYNC_REQUIRED -> {
                                val token = try { ReplyCodec.eventGeneration(reply.body) } finally { reply.body.fill(0) }
                                if (token == generationState.value && token != 0uL) {
                                    send(CoreUpdate.Terminal("resync_required", null, token)); break
                                }
                                if (token == null) { send(CoreUpdate.Failure(CoreError.InvalidResponse())); break }
                                delay(pause); pause = (pause * 2).coerceAtMost(100)
                            }
                            else -> when (val row = ReplyCodec.decodeEvent(reply, filter.accountId, generationState.value)) {
                                is CoreResult.Failure -> { send(CoreUpdate.Failure(row.error)); return@launch }
                                is CoreResult.Success -> {
                                    pause = 10
                                    row.value?.let { owned ->
                                        try { send(CoreUpdate.Events(owned, generationState.value)) }
                                        catch (cancelled: CancellationException) { owned.close(); throw cancelled }
                                    }
                                }
                            }
                        }
                    }
                } catch (_: IllegalArgumentException) {
                    send(CoreUpdate.Failure(CoreError.InvalidArgument(Effect.NONE)))
                } finally {
                    withContext(NonCancellable) {
                        if (subscription != 0L) releaseOperation(subscription)
                        guard.withLock { eventJob = null }
                    }
                    close()
                }
            }
            guard.withLock { eventJob = pump }
            pump.start()
            awaitClose { pump.cancel() }
        } finally {
            withContext(NonCancellable) { pump?.cancelAndJoin(); eventLane.unlock() }
        }
    }.buffer(0)

    internal suspend fun resetEventsAfterSnapshot(expectedGeneration: ULong): CoreResult<JsonObject> = withContext(io) {
        eventLane.withLock {
            reapCleanup()?.let { return@withLock CoreResult.Failure(it) }
            guard.withLock {
                if (closing) CoreResult.Failure(CoreError.Closed())
                else ReplyCodec.decode(NativeReply(native.eventReset(core, expectedGeneration.toLong()), byteArrayOf()))
            }
        }
    }

    suspend fun close(): CoreResult<JsonObject> = withContext(io + NonCancellable) {
        shutdown.withLock {
            closeResult?.let { return@withLock it }
            val pump = guard.withLock { closing = true; eventJob.also { it?.cancel() } }
            pump?.join()
            val ids = guard.withLock { operations.toList() }
            ids.forEach { releaseOperation(it) }
            val result = guard.withLock {
                val reply = native.close(core)
                ReplyCodec.decode(reply).also { decoded ->
                    if (decoded is CoreResult.Success) { freed = true; operations.clear(); pendingRelease.clear() }
                }
            }
            if (result is CoreResult.Success) cleanupState.value = null
            if (result is CoreResult.Success) closeResult = result
            result
        }
    }

    /**
     * Background (C-ABI-SUSPEND-01): the shared event pump pauses first (its collectors stay registered and get no
     * terminal), then the core stops networking and closes its files while the unlocked accounts stay in memory.
     * Calls made while suspended are refused with [SdkStatus.SUSPENDED].
     */
    suspend fun suspend(): CoreResult<JsonObject> = withContext(io + NonCancellable) {
        shutdown.withLock {
            if (guard.withLock { closing }) return@withLock CoreResult.Failure(CoreError.Closed())
            events.pause()
            ReplyCodec.decode(NativeReply(native.suspendClient(core), byteArrayOf())).also { result ->
                // Core refused suspend before entering background (e.g. AccountBusy): restore the event pump.
                if (result is CoreResult.Failure && result.error.code == SdkStatus.ACCOUNT_BUSY.code) {
                    events.resume()
                }
            }
        }
    }

    /** Foreground: the core reopens its files and reconnects (no account code); the event pump restarts with a resync. */
    suspend fun resume(): CoreResult<JsonObject> = withContext(io + NonCancellable) {
        shutdown.withLock {
            if (guard.withLock { closing }) return@withLock CoreResult.Failure(CoreError.Closed())
            ReplyCodec.decode(NativeReply(native.resumeClient(core), byteArrayOf())).also {
                if (it is CoreResult.Success) events.resume()
            }
        }
    }

    /** Release only a terminal failed close; Pending keeps ownership and never proves lease release. */
    suspend fun releaseFailedClose(): CoreResult<JsonObject> = withContext(io + NonCancellable) {
        shutdown.withLock {
            guard.withLock {
                if (!closing) return@withLock CoreResult.Failure(CoreError.InvalidArgument(Effect.NONE))
                val code = native.releaseClosed(core)
                if (code == 0) { freed = true; operations.clear(); pendingRelease.clear() }
                ReplyCodec.decode(NativeReply(code, byteArrayOf()))
            }
        }
    }

    /** Real-time SPSC PCM capture. Lock-free; safe to call from the audio capture thread. */
    fun mediaCapture(mediaToken: Long, ioGeneration: Long, pcm: ShortArray, samples: Int = 960): Int =
        if (closing) CLOSED_STATUS else native.mediaCapture(core, mediaToken, ioGeneration, pcm, samples)

    /** Real-time SPSC PCM render. Lock-free; safe to call from the audio render thread. */
    fun mediaRender(mediaToken: Long, ioGeneration: Long, pcm: ShortArray, samples: Int = 960): Int =
        if (closing) CLOSED_STATUS else native.mediaRender(core, mediaToken, ioGeneration, pcm, samples)

    /** Submit one H.264 AVCC access unit (<= 48,000 B) into the live in-process video engine. */
    fun videoSubmit(
        account: ByteArray,
        callId: ByteArray,
        frameId: Long,
        ptsUs: Long,
        trackRevision: Int,
        configRevision: Int,
        rotation: Int,
        flags: Int,
        au: ByteArray,
        auLen: Int,
    ): Int = if (closing) {
        CLOSED_STATUS
    } else {
        native.videoSubmit(core, account, callId, frameId, ptsUs, trackRevision, configRevision, rotation, flags, au, auLen)
    }

    /** Take one complete H.264 AVCC access unit out of the live engine. */
    fun videoTake(account: ByteArray, callId: ByteArray, metaOut: LongArray, auOut: ByteArray): Int =
        if (closing) CLOSED_STATUS else native.videoTake(core, account, callId, metaOut, auOut)

    /** Read video bitrate target and keyframe request/ack revisions. */
    fun videoStatus(account: ByteArray, callId: ByteArray, statusOut: IntArray): Int =
        if (closing) CLOSED_STATUS else native.videoStatus(core, account, callId, statusOut)

    /**
     * Notify the native client that the host operating system's default network changed.
     * Non-blocking and safe to call from any OS network callback thread; returns [CLOSED_STATUS] if closing.
     */
    fun notifyNetworkChanged(kind: NetworkChangeKind, label: String? = null): Int {
        if (closing) return CLOSED_STATUS
        val raw = if (kind == NetworkChangeKind.LOST) null else label?.takeIf { it.isNotEmpty() }
        val bytes = raw?.encodeToByteArray()
        val bounded = if (bytes != null && bytes.size > MAX_NETWORK_LABEL_BYTES) {
            bytes.copyOf(MAX_NETWORK_LABEL_BYTES)
        } else {
            bytes
        }
        return try {
            native.networkChanged(core, kind.code, bounded)
        } finally {
            bytes?.fill(0)
            if (bounded !== bytes) bounded?.fill(0)
        }
    }

    companion object {
        const val PENDING = 24
        const val CLOSED_STATUS = 26
        const val RESYNC_REQUIRED = 27
        private const val REQUEST_TIMEOUT_MS = 30_000L
        private const val MAX_FRAME = 1 shl 20
        private const val MAX_NETWORK_LABEL_BYTES = 256
        private const val CLEANUP_ATTEMPTS = 5
        private val SUBSCRIPTION_METHODS = setOf("subscription.open", "bus.subscribe", "subscription.close")

        /**
         * The native subscription request of [filter]. An account's read-model changes (`message.received`,
         * `conversation.changed`, ...) come from its journal, which only `bus.subscribe` tails (SDK
         * `bus/connection.rs`, `bus/subscription.rs`); `subscription.open` with an account only registers topics
         * for daemon pushes and never delivers journal events. Without an account the SDK opens the
         * daemon-scoped backup job stream, which keeps `subscription.open`. Both honour `attended_frontend`.
         */
        internal fun subscriptionRequest(filter: SubscriptionFilter, deadlineUnixMs: Long): CoreRequest =
            if (filter.accountId != null) CoreRequest("bus.subscribe", "bus", filter.accountId, null, filter.body, deadlineUnixMs)
            else CoreRequest("subscription.open", "subscription", null, null, filter.body, deadlineUnixMs)

        internal fun encodeRequest(request: CoreRequest, deadline: Long = request.deadlineUnixMs): ByteArray = buildJsonObject {
            request.accountId?.let { put("account_id", it) }
            request.operationId?.let { put("operation_id", it) }
            put("sdk_api", request.sdkApi); put("method", request.method)
            put("body", request.body); put("deadline_ms", deadline)
        }.toString().toByteArray()

        private fun encodeSecret(request: SecretRequest, body: ByteArray, deadline: Long): ByteArray {
            require(ByteJson(body).parse().kind == 123)
            val metadata = buildJsonObject {
                request.accountId?.let { put("account_id", it) }
                request.operationId?.let { put("operation_id", it) }
                put("sdk_api", request.sdkApi); put("method", request.method); put("deadline_ms", deadline)
            }
            val prefix = (metadata.toString().dropLast(1) + ",\"body\":").toByteArray()
            require(prefix.size.toLong() + body.size + 1 <= MAX_FRAME)
            return ByteArray(prefix.size + body.size + 1).also {
                prefix.copyInto(it); body.copyInto(it, prefix.size); it[it.lastIndex] = 125
            }
        }

        suspend fun open(
            native: NativeCore,
            dataRoot: String,
            expectedDescriptorFingerprint: String,
            io: CoroutineDispatcher = Dispatchers.IO,
            openConfig: CoreOpenConfig = CoreOpenConfig(),
        ): CoreResult<CoreClient> {
            currentCoroutineContext().ensureActive()
            var unreturned = 0L
            try {
                val result = withContext(io + NonCancellable) {
                    val negotiation = ReplyCodec.decode(native.negotiate())
                    if (negotiation is CoreResult.Failure) return@withContext negotiation
                    val version = (negotiation as CoreResult.Success).value
                    if (!CoreCapabilities.matchesPolicy(version)) return@withContext CoreResult.Failure(CoreError.MethodPolicyMismatch)
                    val capabilities = CoreCapabilities.parse(version, expectedDescriptorFingerprint)
                        ?: return@withContext CoreResult.Failure(CoreError.UnsupportedVersion(Effect.NONE))
                    // First-party host: show-once recovery phrases are key-export rows and stay inside this process.
                    val bytes = buildJsonObject {
                        put("data_root", dataRoot)
                        put("allow_secret_exports", true)
                        openConfig.writeTo(this)
                    }.toString().toByteArray()
                    val reply = try { native.open(bytes) } finally { bytes.fill(0) }
                    if (reply.code == 0 && reply.handle != 0L) {
                        reply.body.fill(0)
                        unreturned = reply.handle
                        CoreResult.Success(CoreClient(native, reply.handle, io, capabilities))
                    } else {
                        ReplyCodec.decode(reply) as? CoreResult.Failure
                            ?: CoreResult.Failure(CoreError.InvalidResponse())
                    }
                }
                currentCoroutineContext().ensureActive()
                unreturned = 0L
                return result
            } finally {
                if (unreturned != 0L) withContext(io + NonCancellable) {
                    // No caller received this handle: retain ownership until native shutdown confirms it.
                    var released = false
                    while (!released) {
                        val close = native.close(unreturned)
                        val code = close.code
                        close.body.fill(0)
                        released = code == 0 || (code !in setOf(10, 24) && native.releaseClosed(unreturned) == 0)
                        if (!released) delay(100)
                    }
                }
            }
        }
    }
}
