// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.calls
import kotlinx.coroutines.flow.*
import org.ramflux.data.*
fun callRecord(sequence: ULong = 7u, phase: CallPhase = CallPhase.INCOMING_RINGING) = CallRecord(
    "call", "conversation", "peer", CallDirection.INCOMING,
    phase, sequence, 3u, 1700000000, null, null, null, null, null
)
class FakeCalls : CallDirectoryRepository {
    var reads = 0
    var reading: suspend () -> ClientResult<List<CallRecord>> = { ClientResult.Ready(listOf(callRecord())) }
    val signals = mutableListOf<CallSignal>()
    var signaling: suspend (
        CallSignal
    ) -> ClientResult<CallRecord> = {
        ClientResult.Ready(it.expected.copy(phase = CallPhase.ENDED, sequence = it.expected.sequence + 1u, endReason = "missed"))
    }
    val invalidations = MutableSharedFlow<ClientResult<Unit>>(extraBufferCapacity = 8)
    override suspend fun list(account: String): ClientResult<List<CallRecord>> {
        reads++
        return reading()
    }
    override suspend fun signal(account: String, attempt: CallSignal): ClientResult<CallRecord> {
        signals.add(attempt)
        return signaling(attempt)
    }
    val invites = mutableListOf<String>()
    val inviteVideos = mutableListOf<Boolean>()
    var inviting: suspend (String) -> ClientResult<CallRecord> = {
        ClientResult.Ready(callRecord(phase = CallPhase.OUTGOING_RINGING).copy(direction = CallDirection.OUTGOING, conversation = it))
    }
    override suspend fun invite(account: String, conversation: String, operationId: String, video: Boolean): ClientResult<CallRecord> {
        invites.add(conversation)
        inviteVideos.add(video)
        return inviting(conversation)
    }
    val answers = mutableListOf<CallRecord>()
    val answerVideos = mutableListOf<Boolean>()
    override suspend fun answer(account: String, call: CallRecord, operationId: String, video: Boolean): ClientResult<CallRecord> {
        answers.add(call)
        answerVideos.add(video)
        return ClientResult.Ready(call.copy(phase = CallPhase.CONNECTING, sequence = call.sequence + 1u))
    }
    val videoToggles = mutableListOf<Pair<String, Boolean>>()
    var setVideoHandler: (suspend (String, Boolean) -> ClientResult<CallRecord>)? = null
    override suspend fun setVideo(account: String, callId: String, enabled: Boolean): ClientResult<CallRecord> {
        videoToggles.add(callId to enabled)
        setVideoHandler?.let { return it(callId, enabled) }
        val current = (reading() as? ClientResult.Ready)?.value?.firstOrNull { it.id == callId }
            ?: callRecord(phase = CallPhase.ACTIVE)
        val nextRev = if (enabled) current.video.localRevision + 1 else current.video.localRevision
        val updated = current.copy(
            sequence = current.sequence + 1u,
            video = current.video.copy(
                offered = current.video.offered,
                negotiated = true,
                localEnabled = enabled,
                peerReceiveEnabled = true,
                localRevision = nextRev
            )
        )
        return ClientResult.Ready(updated)
    }
    override fun pending(account: String): CallSignal? = null
    override fun updates(account: String) = invalidations
    override suspend fun audioAvailability(): ClientResult<Unit> = ClientResult.Unavailable(ClientFeature.CALLS)
}
class FakeCallAccounts : AccountAccessRepository {
    var result: ClientResult<AccountCatalog> = ClientResult.Ready(
        AccountCatalog(listOf(AccountSummary("a", "Work", true, "unlocked")), "a")
    )
    override suspend fun list() = result
    override suspend fun select(id: String): ClientResult<Unit> = ClientResult.Unavailable(ClientFeature.ONBOARDING)
    override suspend fun setup(action: AccountSetupAction): ClientResult<Unit> = ClientResult.Unavailable(ClientFeature.ONBOARDING)
}
class FakeCallSession : ClientSessionRepository {
    override val status = MutableStateFlow(ClientSnapshot(ClientPhase.OPEN, 1))
    override suspend fun foreground() {}
    override suspend fun background() {
        status.value = status.value.copy(phase = ClientPhase.CLOSED)
    }
    override suspend fun availability(feature: ClientFeature): ClientResult<Unit> = ClientResult.Ready(Unit)
}
