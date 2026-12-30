// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data

import kotlinx.serialization.json.JsonObject
import org.ramflux.sdk.CoreRequest
import org.ramflux.sdk.CoreResult
import org.ramflux.sdk.CoreUpdate
import org.ramflux.sdk.SecretRequest
import org.ramflux.sdk.SecretReply
import org.ramflux.sdk.SecretBytes
import org.ramflux.sdk.SessionChangedEvent
import org.ramflux.sdk.UsernamePrepared
import org.ramflux.sdk.SecretBody
import org.ramflux.sdk.AndroidCoreHost
import org.ramflux.sdk.HostState
import org.ramflux.sdk.CoreError
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.emptyFlow
import org.ramflux.sdk.SubscriptionFilter
import kotlinx.coroutines.flow.Flow

/** Operation IDs originate at the intent boundary and survive uncertain completions. */
data class RepositoryContext(
    val accountId: String?,
    val operationId: String? = null,
    val deadlineUnixMs: Long = 0,
)

interface RepositoryTransport {
    suspend fun execute(request: CoreRequest): CoreResult<JsonObject>
    suspend fun executeSecret(request: SecretRequest): CoreResult<SecretReply>
    fun updates(filter: SubscriptionFilter): Flow<CoreUpdate>
    suspend fun resetEvents(generation: ULong): CoreResult<JsonObject> = CoreResult.Failure(CoreError.Closed())

    /**
     * Runs [body] with the attended account-code callback of [account] registered (see `CoreClient.withAttendedCode`). The default has
     * no callback, so the core answers `reauth_required` and nothing changes.
     */
    suspend fun <T> withAttendedCode(account: String, answer: suspend () -> CharArray?, body: suspend () -> T): T = body()

    /**
     * Runs [body] with the attended credential callback registered for [account] (or the recovery-delete sentinel when
     * [account] is null). [answer] receives the native action code (`unlock`, `setup`, `phrase`).
     */
    suspend fun <T> withAttendedCredential(account: String?, answer: suspend (Int) -> CharArray?, body: suspend () -> T): T =
        if (account != null) withAttendedCode(account, { answer(1) }, body) else body()

    /**
     * Runs [body] with the event subscription not attended for an account other than [account] (null: any account), see
     * `EventHub.unattended`. The default has no subscription and runs the body.
     */
    suspend fun <T> unattended(account: String?, body: suspend () -> T): T = body()

    /**
     * Account ids whose event subscription the core closed for good (the account locked, or a permission check failed),
     * see `EventHub.terminations`. The default has no subscription and never emits.
     */
    fun subscriptionTerminations(): Flow<String> = emptyFlow()

    /** Account session state transitions emitted by `account.session.changed` (`EventHub.sessionChanges`). */
    fun sessionChanges(): Flow<SessionChangedEvent> = emptyFlow()

    /** [account] was unlocked: a subscription the core closed for good on its lock opens afresh (`EventHub.resubscribeAfterUnlock`). */
    fun resubscribeAfterUnlock(account: String) = Unit

    /** Username prepare and authorize (see `CoreClient.prepareUsernameChange`); the default refuses and erases both inputs. */
    suspend fun prepareUsernameChange(request: SecretRequest, change: JsonObject, phrase: SecretBytes): CoreResult<UsernamePrepared> {
        request.body.close()
        phrase.close()
        return CoreResult.Failure(CoreError.Closed(), request.operationId)
    }

    /** True when the open core negotiated the card runtime (`card_runtime`); false without a client. */
    fun cardRuntimeAvailable(): Boolean = false

    /** Real-time SPSC PCM capture (960 samples, 48 kHz mono s16 native-endian). Lock-free. */
    fun mediaCapture(mediaToken: Long, ioGeneration: Long, pcm: ShortArray, samples: Int = 960): Int = 1

    /** Real-time SPSC PCM render (960 samples, 48 kHz mono s16 native-endian). Lock-free. */
    fun mediaRender(mediaToken: Long, ioGeneration: Long, pcm: ShortArray, samples: Int = 960): Int = 1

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
    ): Int = 1

    /** Take one complete H.264 AVCC access unit out of the live engine. */
    fun videoTake(account: ByteArray, callId: ByteArray, metaOut: LongArray, auOut: ByteArray): Int = 1

    /** Read video bitrate target and keyframe request/ack revisions. */
    fun videoStatus(account: ByteArray, callId: ByteArray, statusOut: IntArray): Int = 1
}

/** Resolve the current host generation for every call and every new collection. */
class SdkRepositoryTransport internal constructor(private val currentClient: () -> org.ramflux.sdk.CoreClient?) : RepositoryTransport {
    constructor(host: AndroidCoreHost) : this({ (host.state.value as? HostState.Running)?.client })
    override suspend fun execute(request: CoreRequest): CoreResult<JsonObject> {
        val client = currentClient()
        if (client == null) {
            org.ramflux.sdk.sdkDebugEvent("sdk.no_client method=${request.method}")
            return CoreResult.Failure(CoreError.Closed(), request.operationId)
        }
        return client.execute(request)
    }
    override suspend fun executeSecret(request: SecretRequest): CoreResult<SecretReply> {
        val client = currentClient()
        if (client == null) {
            request.body.close()
            org.ramflux.sdk.sdkDebugEvent("sdk.no_client method=${request.method}")
            return CoreResult.Failure(CoreError.Closed(), request.operationId)
        }
        return client.executeSecret(request)
    }
    override suspend fun <T> unattended(account: String?, body: suspend () -> T): T =
        currentClient()?.events?.unattended(account, body) ?: body()

    /** The terminations of the client open when collection starts; a new client is collected again by the caller. */
    override fun subscriptionTerminations(): Flow<String> = flow {
        val client = currentClient() ?: return@flow
        emitAll(client.events.terminations)
    }

    override fun sessionChanges(): Flow<SessionChangedEvent> = flow {
        val client = currentClient() ?: return@flow
        emitAll(client.events.sessionChanges)
    }

    override fun resubscribeAfterUnlock(account: String) {
        currentClient()?.events?.resubscribeAfterUnlock(account)
    }

    override suspend fun prepareUsernameChange(request: SecretRequest, change: JsonObject, phrase: SecretBytes): CoreResult<UsernamePrepared> {
        val client = currentClient()
        if (client == null) {
            request.body.close()
            phrase.close()
            org.ramflux.sdk.sdkDebugEvent("sdk.no_client method=${request.method}")
            return CoreResult.Failure(CoreError.Closed(), request.operationId)
        }
        return client.prepareUsernameChange(request, change, phrase)
    }
    override suspend fun <T> withAttendedCode(account: String, answer: suspend () -> CharArray?, body: suspend () -> T): T {
        val client = currentClient() ?: return body()
        return client.withAttendedCode(account, answer, body)
    }
    override suspend fun <T> withAttendedCredential(account: String?, answer: suspend (Int) -> CharArray?, body: suspend () -> T): T {
        val client = currentClient() ?: return body()
        return client.withAttendedCredential(account, answer, body)
    }
    override fun updates(filter: SubscriptionFilter): Flow<CoreUpdate> = flow {
        val client = currentClient()
        if (client == null) emit(CoreUpdate.Failure(CoreError.Closed()))
        else emitAll(client.events.subscribe(filter))
    }

    override fun cardRuntimeAvailable(): Boolean = currentClient()?.capabilities?.cardRuntime != null

    override fun mediaCapture(mediaToken: Long, ioGeneration: Long, pcm: ShortArray, samples: Int): Int =
        currentClient()?.mediaCapture(mediaToken, ioGeneration, pcm, samples) ?: 26

    override fun mediaRender(mediaToken: Long, ioGeneration: Long, pcm: ShortArray, samples: Int): Int =
        currentClient()?.mediaRender(mediaToken, ioGeneration, pcm, samples) ?: 26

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
        auLen: Int,
    ): Int = currentClient()?.videoSubmit(
        account, callId, frameId, ptsUs, trackRevision, configRevision, rotation, flags, au, auLen
    ) ?: 26

    override fun videoTake(account: ByteArray, callId: ByteArray, metaOut: LongArray, auOut: ByteArray): Int =
        currentClient()?.videoTake(account, callId, metaOut, auOut) ?: 26

    override fun videoStatus(account: ByteArray, callId: ByteArray, statusOut: IntArray): Int =
        currentClient()?.videoStatus(account, callId, statusOut) ?: 26

    /** The shared event hub resets the native queue itself before it reports a resync. */
    override suspend fun resetEvents(generation: ULong): CoreResult<JsonObject> =
        if (currentClient() == null) CoreResult.Failure(CoreError.Closed()) else CoreResult.Success(JsonObject(emptyMap()))
}

/** Carries the SDK's exact descriptor body without a parallel message schema. */
abstract class SdkRepository(private val transport: RepositoryTransport) {
    protected suspend fun execute(
        method: String, sdkApi: String, context: RepositoryContext, body: JsonObject,
    ): CoreResult<JsonObject> = transport.execute(
        CoreRequest(method, sdkApi, context.accountId, context.operationId, body, context.deadlineUnixMs),
    )
    protected suspend fun executeSecret(
        method: String, sdkApi: String, context: RepositoryContext, body: SecretBody,
    ): CoreResult<SecretReply> = transport.executeSecret(
        SecretRequest(method, sdkApi, context.accountId, context.operationId, body, context.deadlineUnixMs),
    )

    /**
     * Dispatches [method] using its generated [org.ramflux.sdk.SdkMethodPolicy] classification once the pinned Core
     * table carries it (or when [hasMethod] enables it in tests), returning the raw [SecretReply] or `null` while the
     * method is not yet in the pinned table.
     */
    internal suspend fun executeOptionalClassifiedReply(
        method: String,
        sdkApi: String,
        context: RepositoryContext,
        body: JsonObject,
        hasMethod: (String) -> Boolean = { org.ramflux.sdk.SdkMethodPolicy.methods[it]?.bridgeAllowed == true }
    ): CoreResult<SecretReply>? {
        val policy = org.ramflux.sdk.SdkMethodPolicy.methods[method]?.takeIf { it.bridgeAllowed }
        if (policy == null && !hasMethod(method)) return null
        val capability = policy?.capability ?: sdkApi
        val useSecret = policy == null || policy.secretInput || policy.secretOutput
        return if (useSecret) {
            val secretBody = if (policy != null && !policy.secretInput) {
                SecretBody.publicJson(method, body)
            } else {
                SecretBody.takeJson(body.toString().toByteArray(Charsets.UTF_8))
            }
            executeSecret(method, capability, context, secretBody)
        } else {
            when (val res = execute(method, capability, context, body)) {
                is CoreResult.Success -> CoreResult.Success(SecretReply.fromPublicJson(res.value))
                is CoreResult.Failure -> res
            }
        }
    }

    /**
     * Dispatches [method] using its generated [org.ramflux.sdk.SdkMethodPolicy] classification once the pinned Core
     * table carries it (or when [hasMethod] enables it in tests), returning `null` while the method is not yet in
     * the pinned table so optimistic local state works before and after `sync-sdk-policy.py` runs.
     */
    internal suspend fun executeOptionalClassified(
        method: String,
        sdkApi: String,
        context: RepositoryContext,
        body: JsonObject,
        hasMethod: (String) -> Boolean = { org.ramflux.sdk.SdkMethodPolicy.methods.containsKey(it) },
    ): CoreResult<Unit>? = when (val res = executeOptionalClassifiedReply(method, sdkApi, context, body, hasMethod)) {
        null -> null
        is CoreResult.Success -> {
            res.value.close()
            CoreResult.Success(Unit)
        }
        is CoreResult.Failure -> res
    }

    fun updates(filter: SubscriptionFilter): Flow<CoreUpdate> = transport.updates(filter)
}
