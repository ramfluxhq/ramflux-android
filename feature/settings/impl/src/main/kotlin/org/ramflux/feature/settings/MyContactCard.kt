// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.settings

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.ramflux.data.AccountAccessRepository
import org.ramflux.data.AccountSecurityRepository
import org.ramflux.data.ClientPhase
import org.ramflux.data.ClientResult
import org.ramflux.data.ClientSessionRepository
import org.ramflux.data.ContactDirectoryRepository
import org.ramflux.data.OwnContactCard
import org.ramflux.data.UnavailableAccountSecurityRepository
import org.ramflux.designsystem.LocalRFTheme
import org.ramflux.designsystem.UiText
import org.ramflux.designsystem.failureSentence
import org.ramflux.designsystem.kit.ContactCardQrKind
import org.ramflux.designsystem.kit.InvitationQr
import org.ramflux.designsystem.kit.KitMyContactCardContent
import org.ramflux.designsystem.kit.KitMyContactCardModel
import org.ramflux.designsystem.kit.KitPageHeader
import org.ramflux.designsystem.kit.QrCodeDecoder
import org.ramflux.feature.settings.impl.R

/**
 * This account's own contact card. [text] is the full `ramflux-card:v3:` form for copy/share;
 * [qrPayload] and [qrKind] describe the compact scannable QR payload encoded into [qrModules]
 * (claimed `@username`, compact link, or born-v3 `principal_id`). Public values only.
 */
@Immutable data class MyCardState(
    val loading: Boolean = true,
    val text: String? = null,
    val link: String? = null,
    val qrModules: Int = 0,
    val failed: Boolean = false,
    val failureMessage: UiText? = null,
    val displayName: String? = null,
    val username: String? = null,
    val qrPayload: String? = null,
    val qrKind: ContactCardQrKind? = null
)

@HiltViewModel
class MyContactCardViewModel @Inject constructor(
    private val accounts: AccountAccessRepository,
    private val contacts: ContactDirectoryRepository,
    private val session: ClientSessionRepository,
    private val security: AccountSecurityRepository = UnavailableAccountSecurityRepository
) : ViewModel() {
    private val local = MutableStateFlow(MyCardState())
    val state: StateFlow<MyCardState> = local.asStateFlow()
    private var qr: InvitationQr? = null
    private var job: Job? = null

    fun load() {
        job?.cancel()
        qr?.close()
        qr = null
        if (session.status.value.phase != ClientPhase.OPEN) {
            local.value = MyCardState(loading = false, failed = true)
            return
        }
        local.value = MyCardState()
        val generation = session.status.value.generation
        job = viewModelScope.launch {
            val active = (accounts.list() as? ClientResult.Ready)?.value?.let { catalog ->
                catalog.accounts.firstOrNull { it.id == catalog.activeId && it.unlocked }
            }
            if (session.status.value.phase != ClientPhase.OPEN || session.status.value.generation != generation) {
                local.value = MyCardState(loading = false, failed = true)
                return@launch
            }
            if (active == null) {
                val failureMessage = failureSentence(0, "my_card_active_null", null)
                local.value = MyCardState(loading = false, failed = true, failureMessage = failureMessage)
                return@launch
            }
            val card = contacts.ownCard(active.id)
            if (session.status.value.phase != ClientPhase.OPEN || session.status.value.generation != generation) {
                local.value = MyCardState(loading = false, failed = true)
                return@launch
            }
            val ready = (card as? ClientResult.Ready)?.value
            if (ready == null) {
                val failureMessage = when (card) {
                    is ClientResult.Failed -> failureSentence(
                        card.problem.code,
                        card.problem.statusName,
                        card.problem.check
                    )
                    is ClientResult.Unavailable -> failureSentence(0, "my_card_unavailable", card.reason.name)
                    is ClientResult.Ready -> null
                }
                local.value = MyCardState(
                    loading = false,
                    failed = true,
                    failureMessage = failureMessage,
                    displayName = active.label
                )
                return@launch
            }
            val resolvedName = active.label?.takeIf { it.isNotBlank() }
                ?: QrCodeDecoder.extractV3CardDisplayName(ready.link)
                ?: QrCodeDecoder.extractV3CardDisplayName(ready.text)
            publish(resolvedName, ready, username = null)
            val usernameStatus = (security.usernameStatus(active.id) as? ClientResult.Ready)?.value
            val claimedUsername = usernameStatus
                ?.takeIf { it.state == USERNAME_STATE_COMMITTED }
                ?.name
                ?.takeIf { it.isNotBlank() }
            if (session.status.value.phase != ClientPhase.OPEN || session.status.value.generation != generation) return@launch
            if (claimedUsername != null) {
                publish(resolvedName, ready, username = claimedUsername)
            }
        }
    }

    private fun publish(displayName: String?, card: OwnContactCard, username: String?) {
        val selected = QrCodeDecoder.selectContactCardQrPayload(card.link, card.text, username)
        qr?.close()
        qr = InvitationQr.encode(selected.payload.toCharArray())
        local.value = MyCardState(
            loading = false,
            text = card.text,
            link = card.link,
            qrModules = qr?.modules ?: 0,
            failed = false,
            displayName = displayName,
            username = username,
            qrPayload = selected.payload,
            qrKind = selected.kind
        )
    }

    fun lendQr(block: ((Int, Int) -> Boolean) -> Unit) {
        qr?.lend(block)
    }

    fun close() {
        job?.cancel()
        qr?.close()
        qr = null
        local.value = MyCardState()
    }

    override fun onCleared() {
        qr?.close()
        super.onCleared()
    }
}

@Composable
internal fun MyContactCard(
    state: MyCardState,
    lendQr: (((Int, Int) -> Boolean) -> Unit) -> Unit,
    onRetry: () -> Unit,
    onScan: (() -> Unit)? = null,
    onClose: () -> Unit
) {
    val theme = LocalRFTheme.current
    BackHandler { onClose() }
    Column(Modifier.fillMaxSize().background(theme.bg).testTag("my-card-page")) {
        KitPageHeader(stringResource(R.string.settings_my_card), onBack = onClose, tag = "my-card-header")
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(theme.gap.dp)) {
            KitMyContactCardContent(
                model = KitMyContactCardModel(
                    loading = state.loading,
                    failed = state.failed,
                    failureMessage = state.failureMessage,
                    displayName = state.displayName,
                    username = state.username,
                    cardText = state.text,
                    cardLink = state.link,
                    qrPayload = state.qrPayload,
                    qrKind = state.qrKind,
                    qrModules = state.qrModules
                ),
                lendQr = lendQr,
                onRetry = onRetry,
                onScan = onScan
            )
        }
    }
}

private const val USERNAME_STATE_COMMITTED = "committed"
