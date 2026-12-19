// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.onboarding

import android.content.ClipboardManager
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import org.ramflux.data.AccountCode
import org.ramflux.designsystem.LocalRFTheme
import org.ramflux.designsystem.kit.KitButton
import org.ramflux.designsystem.kit.KitButtonKind
import org.ramflux.designsystem.kit.KitButtonSize
import org.ramflux.designsystem.kit.KitEmpty
import org.ramflux.designsystem.kit.KitTextField
import org.ramflux.designsystem.kit.KitTipBar
import org.ramflux.designsystem.kit.LtrCode
import org.ramflux.designsystem.kit.sasGlyph
import org.ramflux.designsystem.render
import org.ramflux.feature.onboarding.impl.R

/** Erasable buffers for `device.pair.join`; neither the invitation token nor the account codes enter screen state. */
internal class PairJoinEntry(initialDeviceName: String = "") {
    val token = ErasableBuffer()
    val code = ErasableBuffer()
    val repeat = ErasableBuffer()
    var deviceName by mutableStateOf(initialDeviceName)
    private var revision by mutableIntStateOf(0)

    fun edited() {
        revision++
    }

    fun isTrivial(): Boolean {
        revision
        val first = code.owned()
        return first.size == AccountCode.DIGITS && AccountCode.newCodeRefusal(first) != null
    }

    fun isMismatch(): Boolean {
        revision
        val first = code.owned()
        val second = repeat.owned()
        return first.size == AccountCode.DIGITS &&
            AccountCode.newCodeRefusal(first) == null &&
            second.size == AccountCode.DIGITS &&
            !constantTimeEquals(first, second)
    }

    fun ready(): Boolean {
        revision
        val first = code.owned()
        val second = repeat.owned()
        return !token.isBlank() &&
            AccountCode.complete(first) &&
            AccountCode.newCodeRefusal(first) == null &&
            second.size == AccountCode.DIGITS &&
            constantTimeEquals(first, second)
    }

    fun clear() {
        token.clear()
        code.clear()
        repeat.clear()
        revision++
    }
}

@Composable
internal fun PairJoinPage(state: OnboardingState, entry: PairJoinEntry, onAction: (OnboardingAction) -> Unit) {
    val theme = LocalRFTheme.current
    val context = LocalContext.current
    val clipboard = remember(context) { context.getSystemService(ClipboardManager::class.java) }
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
            KitTextField(
                entry.deviceName,
                { entry.deviceName = it.take(PAIR_DEVICE_NAME_LIMIT) },
                stringResource(R.string.ui_pair_device_name_label),
                helper = stringResource(R.string.ui_pair_device_name_helper),
                enabled = !state.busy,
                tag = "join-pair-device-name"
            )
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
            KitButton(
                stringResource(R.string.ui_pair_paste_code),
                {
                    val clip = clipboard?.primaryClip
                    val item = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)
                    val pasted = item?.coerceToText(context)?.toString()?.trim().orEmpty()
                    if (pasted.isNotEmpty()) {
                        entry.token.replace(pasted.take(PAIR_TOKEN_LIMIT).toCharArray())
                        entry.edited()
                    }
                },
                kind = KitButtonKind.Secondary,
                size = KitButtonSize.Compact,
                enabled = !state.busy,
                tag = "join-pair-paste"
            )
            AccountCodeField(
                entry.code,
                stringResource(R.string.ui_account_code),
                "join-pair-code",
                enabled = !state.busy,
                error = if (entry.isTrivial()) stringResource(R.string.ui_code_trivial) else null,
                helper = stringResource(R.string.ui_account_code_explanation),
                onEdited = entry::edited
            )
            AccountCodeField(
                entry.repeat,
                stringResource(R.string.ui_repeat_account_code),
                "join-pair-code-repeat",
                enabled = !state.busy,
                error = if (entry.isMismatch()) stringResource(R.string.backup_code_mismatch) else null,
                onEdited = entry::edited
            )
            OnboardingLegalLinks()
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
private const val PAIR_DEVICE_NAME_LIMIT = 64
private val SPACE = Char(0x20).toString()
