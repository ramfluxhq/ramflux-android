// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.cards
import kotlinx.coroutines.flow.MutableStateFlow
import org.ramflux.data.*
import org.ramflux.data.cards.CardSessionRepository
import org.ramflux.data.cards.UnavailableCardSessionRepository
class FakeCardHost : CardSessionRepository by UnavailableCardSessionRepository() {
    var calls = 0
    var checking: suspend () -> ClientResult<Unit> = { ClientResult.Unavailable(ClientFeature.CARDS) }
    override suspend fun availability(): ClientResult<Unit> {
        calls++
        return checking()
    }
}
class FakeCardSession : ClientSessionRepository {
    override val status = MutableStateFlow(ClientSnapshot(ClientPhase.OPEN, 1))
    override suspend fun foreground() {
        status.value = ClientSnapshot(ClientPhase.OPEN, status.value.generation + 1)
    }
    override suspend fun background() {
        status.value = ClientSnapshot(ClientPhase.CLOSED, status.value.generation + 1)
    }
    override suspend fun availability(feature: ClientFeature): ClientResult<Unit> = ClientResult.Ready(Unit)
}
