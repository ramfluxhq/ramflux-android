// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.*
import org.ramflux.sdk.*

internal class DefaultCallDirectoryRepository(private val transport: RepositoryTransport) : CallDirectoryRepository {
    private val source = DefaultCallsRepository(transport)
    private data class Attempt(val signal: CallSignal, var result: ClientResult<CallRecord>?)
    private val journal = mutableMapOf<String, Attempt>()
    override suspend fun list(account: String): ClientResult<List<CallRecord>> {
        if (account.isBlank() || account.length > 4096) return invalid()
        val result = decode(source.list(RepositoryContext(account), buildJsonObject {}), CallMetadataReader::list) { rows -> rows.map { it.app() } }
        val attempt = synchronized(journal) { journal[account] }
        if (attempt != null && pending(account) != null && result is ClientResult.Ready) {
            result.value.find { it.sameCallIdentity(attempt.signal.expected) && it.phase == CallPhase.ENDED }?.let { row ->
                synchronized(journal) { if (journal[account] === attempt) attempt.result = ClientResult.Ready(row) }
            }
        }
        return result
    }
    override fun pending(account: String): CallSignal? = synchronized(journal) { journal[account]?.takeIf {
        it.result == null || (it.result as? ClientResult.Failed)?.problem?.outcome == ClientOutcome.UNKNOWN
    }?.signal }
    private fun inFlight(account: String): Boolean = synchronized(journal) { journal[account]?.result == null && account in journal }
    override suspend fun signal(account: String, attempt: CallSignal): ClientResult<CallRecord> {
        if (account.isBlank() || account.length > 4096 || !Regex("[a-z0-9-]{1,128}").matches(attempt.operationId) ||
            !attempt.expected.canHangup || (attempt.decline && !attempt.expected.canDecline)) return invalid()
        val old = synchronized(journal) { journal[account] }
        if (old?.signal?.operationId == attempt.operationId) {
            if (old.signal != attempt) return invalid()
            return old.result ?: unknown()
        }
        // Only an actively in-flight request blocks; an explicit user retry with a fresh operationId
        // supersedes a previous settled UNKNOWN outcome instead of permanently wedging hangup.
        if (inFlight(account)) return unknown()
        val current = list(account)
        if (current !is ClientResult.Ready) return current.failure()
        val row = current.value.find { it.id == attempt.expected.id } ?: return invalid()
        if (!row.sameCallIdentity(attempt.expected)) return invalid()
        if (row.phase == CallPhase.ENDED) return ClientResult.Ready(row)
        if (attempt.decline && (row.direction != CallDirection.INCOMING || row.phase != CallPhase.INCOMING_RINGING)) {
            return ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 18, ClientOutcome.NONE))
        }
        if (!attempt.decline && !row.canHangup) {
            return ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 18, ClientOutcome.NONE))
        }
        val entry = Attempt(attempt, null)
        val reserved = synchronized(journal) {
            if (inFlight(account) || (journal.size >= 32 && account !in journal)) false else { journal[account] = entry; true }
        }
        if (!reserved) return unknown()
        try {
            val body = SecretBody.fields { publicText("call_id", attempt.expected.id) }
            val context = RepositoryContext(account, attempt.operationId)
            val reply = if (attempt.decline) source.reject(context, body) else source.hangup(context, body)
            val result = decode(reply, CallMetadataReader::record) {
                val actual = it.app()
                require(actual.sameCallIdentity(attempt.expected) && actual.phase == CallPhase.ENDED)
                actual
            }
            synchronized(journal) { entry.result = result }
            return result
        } catch(cancelled: CancellationException) { synchronized(journal) { entry.result = unknown() }; throw cancelled }
        catch(_: Exception) { val result = unknown(); synchronized(journal) { entry.result = result }; return result }
    }
    override suspend fun audioAvailability(): ClientResult<Unit> = ClientResult.Ready(Unit)

    /**
     * Subscribes to `call.changed` journal events without unconditional background polling;
     * stops with the collector. Bounded fallback polling runs only inside the active call session.
     */
    override fun updates(account: String): Flow<ClientResult<Unit>> {
        if (account.isBlank() || account.length > 4096) return flowOf(invalid())
        return source.updates(
            SubscriptionFilter(
                account,
                buildJsonObject {
                    putJsonArray("topics") { add(JsonPrimitive("call.changed")) }
                }
            )
        ).mapNotNull { update ->
            when (update) {
                is CoreUpdate.Events -> {
                    val decoded = CallMetadataReader.event(update.body)
                    if (decoded is CallEventDisplay.CallChanged) ClientResult.Ready(Unit) else null
                }
                is CoreUpdate.Terminal -> ClientResult.Ready(Unit)
                is CoreUpdate.Failure -> null
            }
        }
    }

    override suspend fun mediaOpen(account: String, callId: String, expectedSeq: ULong): ClientResult<CallMediaState> {
        if (account.isBlank() || account.length > 4096 || callId.isBlank() || callId.length > 256) return invalid()
        val body = SecretBody.fields {
            publicText("call_id", callId)
            publicText("expected_seq", expectedSeq.toString())
        }
        return decode(source.mediaOpen(RepositoryContext(account), body), CallMetadataReader::media) { it.app() }
    }

    override suspend fun mediaStatus(account: String, mediaToken: ULong): ClientResult<CallMediaState> {
        if (account.isBlank() || account.length > 4096 || mediaToken == 0uL) return invalid()
        val body = SecretBody.fields {
            publicText("media_token", mediaToken.toString())
        }
        return decode(source.mediaStatus(RepositoryContext(account), body), CallMetadataReader::media) { it.app() }
    }

    override suspend fun mediaAudioRoute(
        account: String,
        mediaToken: ULong,
        ioGeneration: ULong,
        routeGeneration: ULong,
        route: CallAudioRoute,
        aec: CallAecState,
        microphonePermission: CallMicPermission,
    ): ClientResult<CallMediaState> {
        if (account.isBlank() || account.length > 4096 || mediaToken == 0uL || routeGeneration == 0uL) return invalid()
        val body = SecretBody.fields {
            publicText("media_token", mediaToken.toString())
            publicText("io_generation", ioGeneration.toString())
            publicText("route_generation", routeGeneration.toString())
            publicText("route", route.wire)
            publicText("aec", aec.wire)
            publicText("microphone_permission", microphonePermission.wire)
        }
        return decode(source.mediaAudio_route(RepositoryContext(account), body), CallMetadataReader::media) { it.app() }
    }

    override suspend fun mediaAudioActive(
        account: String,
        mediaToken: ULong,
        ioGeneration: ULong,
        active: Boolean,
    ): ClientResult<CallMediaState> {
        if (account.isBlank() || account.length > 4096 || mediaToken == 0uL) return invalid()
        val body = SecretBody.fields {
            publicText("media_token", mediaToken.toString())
            publicText("io_generation", ioGeneration.toString())
            publicFlag("active", active)
        }
        return decode(source.mediaAudio_active(RepositoryContext(account), body), CallMetadataReader::media) { it.app() }
    }

    override suspend fun mediaSetMuted(
        account: String,
        mediaToken: ULong,
        ioGeneration: ULong,
        muted: Boolean,
    ): ClientResult<CallMediaState> {
        if (account.isBlank() || account.length > 4096 || mediaToken == 0uL) return invalid()
        val body = SecretBody.fields {
            publicText("media_token", mediaToken.toString())
            publicText("io_generation", ioGeneration.toString())
            publicFlag("muted", muted)
        }
        return decode(source.mediaSet_muted(RepositoryContext(account), body), CallMetadataReader::media) { it.app() }
    }

    override suspend fun mediaClose(account: String, mediaToken: ULong): ClientResult<Unit> {
        if (account.isBlank() || account.length > 4096 || mediaToken == 0uL) return invalid()
        val body = SecretBody.fields {
            publicText("media_token", mediaToken.toString())
        }
        return decode(source.mediaClose(RepositoryContext(account), body), CallMetadataReader::mediaClose) { Unit }
    }

    override fun mediaCapture(mediaToken: ULong, ioGeneration: ULong, pcm: ShortArray, samples: Int): Int =
        transport.mediaCapture(mediaToken.toLong(), ioGeneration.toLong(), pcm, samples)

    override fun mediaRender(mediaToken: ULong, ioGeneration: ULong, pcm: ShortArray, samples: Int): Int =
        transport.mediaRender(mediaToken.toLong(), ioGeneration.toLong(), pcm, samples)

    override fun videoSubmit(
        account: String,
        callId: String,
        frameId: Long,
        ptsUs: Long,
        trackRevision: Int,
        configRevision: Int,
        rotation: Int,
        flags: Int,
        au: ByteArray,
        auLen: Int,
    ): Int {
        if (account.isBlank() || account.length > 4096 || callId.isBlank() || callId.length > 256) return 1
        return transport.videoSubmit(
            account.toByteArray(Charsets.UTF_8),
            callId.toByteArray(Charsets.UTF_8),
            frameId,
            ptsUs,
            trackRevision,
            configRevision,
            rotation,
            flags,
            au,
            auLen,
        )
    }

    override fun videoTake(account: String, callId: String, metaOut: LongArray, auOut: ByteArray): Int {
        if (account.isBlank() || account.length > 4096 || callId.isBlank() || callId.length > 256) return 1
        return transport.videoTake(
            account.toByteArray(Charsets.UTF_8),
            callId.toByteArray(Charsets.UTF_8),
            metaOut,
            auOut,
        )
    }

    override fun videoStatus(account: String, callId: String, statusOut: IntArray): Int {
        if (account.isBlank() || account.length > 4096 || callId.isBlank() || callId.length > 256) return 1
        return transport.videoStatus(
            account.toByteArray(Charsets.UTF_8),
            callId.toByteArray(Charsets.UTF_8),
            statusOut,
        )
    }

    override suspend fun setVideo(account: String, callId: String, enabled: Boolean): ClientResult<CallRecord> {
        if (account.isBlank() || account.length > 4096 || callId.isBlank() || callId.length > 256) return invalid()
        val body = SecretBody.fields {
            publicText("call_id", callId)
            publicFlag("enabled", enabled)
        }
        val reply = transport.executeSecret(SecretRequest(MEDIA_SET_VIDEO_METHOD, "call", account, null, body, 0))
        return when (reply) {
            is CoreResult.Success -> decode(reply, CallMetadataReader::record) { it.app() }
            is CoreResult.Failure -> when (reply.error) {
                is CoreError.UnsupportedVersion ->
                    ClientResult.Unavailable(ClientFeature.CALLS, UnavailableReason.UNSUPPORTED_BY_CORE)
                else -> ClientResult.Failed(reply.error.appProblem())
            }
        }
    }

    override fun mediaUpdates(account: String): Flow<CallMediaUpdate> {
        if (account.isBlank() || account.length > 4096) return emptyFlow()
        return source.updates(
            SubscriptionFilter(
                account,
                buildJsonObject {
                    putJsonArray("topics") { add(JsonPrimitive("call.media.changed")) }
                }
            )
        ).mapNotNull { update ->
            when (update) {
                is CoreUpdate.Events ->
                    (CallMetadataReader.event(update.body) as? CallEventDisplay.MediaChanged)?.media?.app()
                        ?.let { CallMediaUpdate.Row(it) }
                is CoreUpdate.Terminal -> CallMediaUpdate.Resync
                is CoreUpdate.Failure -> null
            }
        }
    }

    override suspend fun invite(
        account: String,
        conversation: String,
        operationId: String,
        video: Boolean,
    ): ClientResult<CallRecord> {
        if (account.isBlank() || account.length > 4096 || conversation.isBlank() || conversation.length > 256 ||
            !Regex("[a-z0-9-]{1,128}").matches(operationId)) return invalid()
        if (NotepadSpec.isNotepadId(conversation) || conversation == account) {
            return ClientResult.Failed(
                ClientProblem(
                    ClientFailureKind.FAILED,
                    1,
                    ClientOutcome.REFUSED,
                    statusName = "InvalidTarget",
                    check = "InvalidTarget",
                ),
            )
        }
        val body = SecretBody.fields {
            publicText("conversation_id", conversation)
            if (video) publicFlag("video", true)
        }
        return decode(source.invite(RepositoryContext(account, operationId), body), CallMetadataReader::record) { it.app() }
    }

    override suspend fun answer(
        account: String,
        call: CallRecord,
        operationId: String,
        video: Boolean,
    ): ClientResult<CallRecord> {
        if (account.isBlank() || account.length > 4096 || !Regex("[a-z0-9-]{1,128}").matches(operationId) ||
            call.direction != CallDirection.INCOMING || call.phase != CallPhase.INCOMING_RINGING) return invalid()
        val body = SecretBody.fields {
            publicText("call_id", call.id)
            if (video) publicFlag("video", true)
        }
        return decode(source.answer(RepositoryContext(account, operationId), body), CallMetadataReader::record) {
            val actual = it.app()
            require(actual.sameCall(call))
            actual
        }
    }
    private fun CallMediaDisplay.app() = CallMediaState(
        callId = callId,
        callSeq = callSeq,
        mediaToken = mediaToken,
        ioGeneration = ioGeneration,
        statusRevision = statusRevision,
        phase = phase,
        authorized = authorized,
        gateReason = gateReason,
        audioActive = audioActive,
        muted = muted,
        routeGeneration = routeGeneration,
        route = when (route) {
            "receiver" -> CallAudioRoute.RECEIVER
            "speaker" -> CallAudioRoute.SPEAKER
            "wired" -> CallAudioRoute.WIRED
            else -> CallAudioRoute.UNAVAILABLE
        },
        aec = when (aec) {
            "enabled" -> CallAecState.ENABLED
            "bypassed" -> CallAecState.BYPASSED
            else -> CallAecState.UNAVAILABLE
        },
        microphonePermission = when (microphonePermission) {
            "granted" -> CallMicPermission.GRANTED
            "denied" -> CallMicPermission.DENIED
            else -> CallMicPermission.UNKNOWN
        },
        sampleRateHz = sampleRateHz,
        channels = channels,
        frameSamples = frameSamples,
    )
    private fun CallDisplay.app() = CallRecord(
        id = id,
        conversation = conversation,
        peer = peer,
        direction = when (direction) {
            "incoming" -> CallDirection.INCOMING
            "outgoing" -> CallDirection.OUTGOING
            else -> CallDirection.UNKNOWN
        },
        phase = when (state) {
            "incoming_ringing" -> CallPhase.INCOMING_RINGING
            "outgoing_ringing" -> CallPhase.OUTGOING_RINGING
            "connecting" -> CallPhase.CONNECTING
            "active" -> CallPhase.ACTIVE
            "ended" -> CallPhase.ENDED
            else -> CallPhase.UNKNOWN
        },
        sequence = sequence,
        mediaGeneration = generation,
        created = created,
        answered = answered,
        ended = ended,
        endReason = endReason,
        failure = failure,
        peerReason = peerReason,
        video = CallVideoState(
            offered = video.offered,
            negotiated = video.negotiated,
            localEnabled = video.localEnabled,
            peerEnabled = video.peerEnabled,
            localReceiveEnabled = video.localReceiveEnabled,
            peerReceiveEnabled = video.peerReceiveEnabled,
            localRevision = video.localRevision,
            peerRevision = video.peerRevision,
            maxRung = video.maxRung,
        ),
    )
    private fun CallRecord.sameCall(other: CallRecord) = id == other.id && conversation == other.conversation && peer == other.peer && direction == other.direction
    private fun CallRecord.sameCallIdentity(other: CallRecord) = id == other.id && conversation == other.conversation && peer == other.peer
    private companion object {
        const val MEDIA_SET_VIDEO_METHOD = "call.media.set_video"
    }
    private fun invalid() = ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.NONE))
    private fun unknown() = ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 16, ClientOutcome.UNKNOWN))
    private fun <T> ClientResult<T>.failure(): ClientResult<Nothing> = when(this) { is ClientResult.Failed -> this; is ClientResult.Unavailable -> this; is ClientResult.Ready -> invalid() }
    private fun <T,R> decode(reply: CoreResult<SecretReply>, reader: (SecretReply) -> CoreResult<T>, transform: (T) -> R): ClientResult<R> = when(reply) {
        is CoreResult.Failure -> ClientResult.Failed(reply.error.appProblem())
        is CoreResult.Success -> when(val result = reader(reply.value)) {
            is CoreResult.Failure -> ClientResult.Failed(result.error.appProblem())
            is CoreResult.Success -> try { ClientResult.Ready(transform(result.value)) } catch(_: Exception) { unknown() }
        }
    }
}
