// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.onboarding

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import org.ramflux.data.AccountCode
import org.ramflux.designsystem.LocalRFTheme
import org.ramflux.designsystem.kit.KitButton
import org.ramflux.designsystem.kit.KitButtonKind
import org.ramflux.designsystem.kit.KitEmpty
import org.ramflux.designsystem.kit.KitTipBar
import org.ramflux.designsystem.kit.LtrCode
import org.ramflux.designsystem.kit.sasGlyph
import org.ramflux.designsystem.render
import org.ramflux.feature.onboarding.impl.R

/** Erasable buffers for `device.pair.join`; neither the invitation token nor the account code enters screen state. */
internal class PairJoinEntry {
    val token = ErasableBuffer()
    val code = ErasableBuffer()
    private var revision by mutableIntStateOf(0)

    fun edited() {
        revision++
    }

    fun ready(): Boolean {
        revision
        return !token.isBlank() && AccountCode.complete(code.owned())
    }

    fun clear() {
        token.clear()
        code.clear()
        revision++
    }
}

@Composable
internal fun PairJoinPage(state: OnboardingState, entry: PairJoinEntry, onAction: (OnboardingAction) -> Unit) {
    val theme = LocalRFTheme.current
    val pairing = state.pairing
    when (pairing.step) {
        JoinPairingStep.FORM -> {
            Text(stringResource(R.string.ui_pair_join_intro), color = theme.secondary, modifier = Modifier.testTag("join-pair-intro"))
            if (state.nodesLoaded && state.nodes.isEmpty()) {
                KitTipBar(stringResource(R.string.ui_pair_need_node), "server", tag = "join-pair-need-node")
                KitButton(
                    stringResource(R.string.ui_set_up_a_connection),
                    { onAction(OnboardingAction.Page(OnboardingPage.CONNECTION)) },
                    kind = KitButtonKind.Secondary,
                    enabled = !state.busy,
                    tag = "join-pair-setup-node"
                )
            }
            ErasableSecretField(
                entry.token,
                stringResource(R.string.ui_pair_token_label),
                "join-pair-token",
                enabled = !state.busy,
                password = true,
                limit = PAIR_TOKEN_LIMIT,
                showToggle = true,
                asciiKeyboard = true,
                wrapShown = true,
                onEdited = entry::edited
            )
            AccountCodeField(
                entry.code,
                stringResource(R.string.ui_account_code),
                "join-pair-code",
                enabled = !state.busy,
                helper = stringResource(R.string.ui_account_code_explanation),
                onEdited = entry::edited
            )
        }
        JoinPairingStep.WAITING, JoinPairingStep.COMPLETING -> {
            KitEmpty(
                "loader-circle",
                stringResource(
                    if (pairing.step == JoinPairingStep.WAITING) R.string.ui_pair_waiting_title else R.string.ui_pair_completing_title
                ),
                pairing.phase?.render() ?: stringResource(R.string.ui_pair_waiting_body),
                tag = "join-pair-waiting"
            )
        }
        JoinPairingStep.COMPARE -> {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(theme.gap.dp)) {
                Text(
                    stringResource(R.string.ui_pair_compare_body),
                    color = theme.secondary,
                    modifier = Modifier.testTag("join-pair-compare")
                )
                LtrCode(
                    pairing.emoji.joinToString(SPACE) { sasGlyph(it) },
                    size = 28f,
                    centered = true,
                    tag = "join-pairing-emoji"
                )
                LtrCode(
                    pairing.emoji.joinToString(SPACE) { (it + 1).toString() },
                    centered = true,
                    tag = "join-pairing-emoji-index"
                )
            }
        }
        JoinPairingStep.COMPLETED -> {
            KitEmpty(
                "circle-check",
                stringResource(R.string.ui_pair_completed_title),
                stringResource(R.string.ui_pair_completed_body),
                tag = "join-pair-completed"
            )
        }
        JoinPairingStep.ENDED -> {
            KitEmpty(
                "circle-alert",
                stringResource(R.string.ui_pair_ended_title),
                pairing.result?.render() ?: stringResource(R.string.ui_pair_ended_body),
                tag = "join-pair-ended"
            )
        }
    }
}

private const val PAIR_TOKEN_LIMIT = 16_384
private val SPACE = Char(0x20).toString()
