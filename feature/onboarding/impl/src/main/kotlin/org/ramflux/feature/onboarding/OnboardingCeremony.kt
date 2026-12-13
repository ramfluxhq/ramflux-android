// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.onboarding

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.dimensionResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.fragment.app.FragmentActivity
import org.ramflux.data.AccountCode
import org.ramflux.designsystem.LocalRFTheme
import org.ramflux.designsystem.kit.KitButton
import org.ramflux.designsystem.kit.KitButtonKind
import org.ramflux.designsystem.kit.KitIcon
import org.ramflux.designsystem.kit.KitPageHeader
import org.ramflux.designsystem.kit.KitRow
import org.ramflux.designsystem.kit.KitRowAction
import org.ramflux.designsystem.kit.KitRowTrailing
import org.ramflux.designsystem.kit.KitTextField
import org.ramflux.designsystem.kit.KitTipBar
import org.ramflux.designsystem.kit.LtrCode
import org.ramflux.designsystem.kit.LtrSecretSlotWord
import org.ramflux.designsystem.kit.LtrSecretWordChip
import org.ramflux.designsystem.kit.LtrSecretWordGrid
import org.ramflux.designsystem.render
import org.ramflux.feature.onboarding.impl.R

@Composable
internal fun CreateAccountPage(state: OnboardingState, onAction: (OnboardingAction) -> Unit, modifier: Modifier = Modifier) {
    val theme = LocalRFTheme.current
    val chosen = state.selectedNode
    val nodeLabel = if (chosen != null && !chosen.isDefault && chosen.url.isNotEmpty()) {
        chosen.url
    } else {
        stringResource(R.string.ui_n01_official_node)
    }
    // MOB-N01 sits on the grouped page tone, with the Kit header without its bottom rule.
    CompositionLocalProvider(LocalRFTheme provides theme.copy(bg = theme.nav)) {
        CreateAccountColumn(state, onAction, nodeLabel, modifier)
    }
}

@Composable
private fun CreateAccountColumn(state: OnboardingState, onAction: (OnboardingAction) -> Unit, nodeLabel: String, modifier: Modifier) {
    val theme = LocalRFTheme.current
    Column(modifier.fillMaxSize().background(theme.bg).testTag("n01")) {
        KitPageHeader(stringResource(R.string.ui_n01_header), onBack = { onAction(OnboardingAction.Back) }, divider = false, tag = "n01")
        Column(
            Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState())
                .padding(start = theme.gap.dp, end = theme.gap.dp, top = theme.gap.dp, bottom = (theme.gap * .5f).dp),
            verticalArrangement = Arrangement.spacedBy(theme.gap.dp)
        ) {
            state.notice?.let { notice -> Text(notice.message.render(), color = theme.text) }
            KitTextField(
                state.displayName,
                { onAction(OnboardingAction.DisplayName(it)) },
                stringResource(R.string.ui_display_name),
                helper = stringResource(R.string.ui_n01_name_helper),
                enabled = !state.busy,
                tag = "display-name",
                imeAction = ImeAction.Done,
                onImeAction = {
                    if (state.sessionReady && !state.busy && state.displayName.isNotBlank()) {
                        onAction(OnboardingAction.BeginCreate)
                    }
                }
            )
            Text(
                stringResource(R.string.ui_n01_nodes),
                style = MaterialTheme.typography.labelLarge.copy(
                    fontSize = theme.size_secondary.sp,
                    lineHeight = theme.size_secondary.sp * 1.45f,
                    fontWeight = FontWeight.SemiBold,
                    color = theme.secondary
                )
            )
            Box(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(theme.radius_card.dp)).background(theme.surface_white)
            ) {
                KitRow(
                    nodeLabel,
                    {},
                    icon = "server",
                    value = stringResource(R.string.ui_n01_selected_node),
                    trailing = KitRowTrailing.None,
                    locked = true,
                    divider = false,
                    testTag = "n01-node"
                )
            }
            KitTipBar(stringResource(R.string.ui_n01_phrase_note), "pencil-line", tag = "n01-note")
        }
        Column(Modifier.fillMaxWidth().padding(horizontal = theme.gap.dp, vertical = (theme.gap * .5f).dp)) {
            KitButton(
                stringResource(R.string.ui_n01_button),
                { onAction(OnboardingAction.BeginCreate) },
                Modifier.fillMaxWidth(),
                enabled = state.sessionReady && !state.busy && state.displayName.isNotBlank(),
                tag = "begin-create"
            )
        }
    }
}

/**
 * The one-time recovery phrase in a crisp 2-column × 12-row numbered (`01`..`24`) card grid.
 * Starts behind an interactive privacy veil on entry so shoulder-surfers cannot glimpse the phrase
 * before the person explicitly taps Reveal. Words stay in borrowed [CharArray] buffers only.
 */
@Composable
internal fun PhrasePage(state: OnboardingState, drawPhrase: (Int, (CharArray) -> Unit) -> Unit) {
    val theme = LocalRFTheme.current
    var revealed by remember(state.phraseSlots) { mutableStateOf(false) }
    val shape = RoundedCornerShape(theme.radius_card.dp)
    Text(stringResource(R.string.ui_write_down_the_recovery_phrase), color = theme.secondary)
    if (!revealed) {
        Column(
            Modifier.fillMaxWidth()
                .clip(shape)
                .background(theme.surface)
                .border(dimensionResource(R.dimen.onboarding_border_stroke), theme.line, shape)
                .padding(theme.gap.dp)
                .testTag("phrase-privacy-veil"),
            verticalArrangement = Arrangement.spacedBy((theme.gap * HALF).dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Box(
                Modifier.size(dimensionResource(R.dimen.onboarding_hero_tile))
                    .clip(RoundedCornerShape(theme.radius_card.dp))
                    .background(theme.primary.copy(alpha = HERO_BG_ALPHA)),
                contentAlignment = Alignment.Center
            ) {
                KitIcon("lock", dimensionResource(R.dimen.onboarding_hero_icon).value, theme.primary)
            }
            Text(
                stringResource(R.string.ui_phrase_veil_title),
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                color = theme.text
            )
            Text(
                stringResource(R.string.ui_phrase_veil_body),
                style = MaterialTheme.typography.bodyMedium,
                color = theme.secondary
            )
            KitButton(
                stringResource(R.string.ui_phrase_reveal),
                { revealed = true },
                Modifier.fillMaxWidth(),
                kind = KitButtonKind.Secondary,
                enabled = !state.busy && state.phraseSlots > 0,
                tag = "phrase-reveal-toggle"
            )
        }
    } else {
        KitButton(
            stringResource(R.string.ui_phrase_hide),
            { revealed = false },
            Modifier.fillMaxWidth(),
            kind = KitButtonKind.Text,
            enabled = !state.busy,
            tag = "phrase-reveal-toggle",
            tagTarget = true
        )
    }
    LtrSecretWordGrid(
        state.phraseSlots,
        revealed = revealed,
        draw = drawPhrase,
        modifier = Modifier.testTag("recovery-phrase"),
        tag = "phrase-word"
    )
}

/** Challenge secrets stay in these buffers. Confirm reads them once and erases them after the call returns. */
internal class ChallengeEntry {
    val words: List<ErasableBuffer> = List(3) { ErasableBuffer() }
    val code = ErasableBuffer()
    var revision by mutableIntStateOf(0)
        private set

    fun edited() {
        revision++
    }

    fun ready(positionCount: Int): Boolean {
        val tick = revision
        return tick >= 0 && positionCount == words.size && words.none { it.isBlank() } && AccountCode.complete(code.owned())
    }
}

/** Local protection step account-code entry holder (erased on submit or leave). */
internal class ProtectEntry {
    val code = ErasableBuffer()
    var revision by mutableIntStateOf(0)
        private set

    fun edited() {
        revision++
    }

    fun ready(): Boolean {
        val tick = revision
        return tick >= 0 && AccountCode.complete(code.owned())
    }
}

@Composable
internal fun ChallengePage(
    state: OnboardingState,
    entry: ChallengeEntry,
    drawChallengeChip: (Int, (CharArray) -> Unit) -> Unit,
    onAction: (OnboardingAction) -> Unit
) {
    if (state.challengeChipCount > 0) {
        ShuffledChipChallengePage(state, drawChallengeChip, onAction)
        return
    }
    // Fallback for direct test states without a volatile chip pool.
    state.challengePositions.forEachIndexed { index, position ->
        if (index < entry.words.size) {
            ErasableSecretField(
                entry.words[index],
                stringResource(R.string.ui_recovery_word_position, position),
                "challenge-$index",
                enabled = !state.busy,
                password = true,
                limit = 64,
                showToggle = true,
                asciiKeyboard = true,
                onEdited = entry::edited
            )
        }
    }
    AccountCodeField(
        entry.code,
        stringResource(R.string.ui_account_code),
        "account-code",
        enabled = !state.busy,
        helper = stringResource(R.string.ui_account_code_explanation),
        onEdited = entry::edited
    )
    // Core allows one word check per ceremony; a failed check ends it, so the person is told before the one try.
    Text(stringResource(R.string.ui_create_one_try), color = LocalRFTheme.current.secondary, modifier = Modifier.testTag("create-one-try"))
}

@Composable
private fun ShuffledChipChallengePage(
    state: OnboardingState,
    drawChallengeChip: (Int, (CharArray) -> Unit) -> Unit,
    onAction: (OnboardingAction) -> Unit
) {
    val theme = LocalRFTheme.current
    val halfGap = (theme.gap * HALF).dp
    val activeSlot = state.challengeSelectedChips.indexOfFirst { it == null }
    val slotShape = RoundedCornerShape(theme.radius_card.dp)
    Text(stringResource(R.string.ui_challenge_chip_intro), color = theme.secondary)
    Row(Modifier.fillMaxWidth().testTag("challenge-slots"), horizontalArrangement = Arrangement.spacedBy(halfGap)) {
        state.challengePositions.forEachIndexed { slotIndex, position ->
            val selectedChip = state.challengeSelectedChips.getOrNull(slotIndex)
            val mismatched = slotIndex in state.challengeMismatchedSlots
            val isActive = slotIndex == activeSlot && !mismatched
            val bg = if (mismatched) theme.danger_bg else theme.surface
            val borderColor = when {
                mismatched -> theme.danger
                isActive -> theme.primary
                else -> theme.line
            }
            val borderWidth = dimensionResource(
                if (mismatched || isActive) R.dimen.onboarding_border_active else R.dimen.onboarding_border_stroke
            )
            val clearLabel = stringResource(R.string.ui_challenge_slot_clear_hint, position)
            val slotLabel = stringResource(R.string.ui_challenge_slot_label, position)
            Column(
                Modifier.weight(1f)
                    .heightIn(min = dimensionResource(R.dimen.onboarding_slot_min))
                    .clip(slotShape)
                    .background(bg)
                    .border(borderWidth, borderColor, slotShape)
                    .clickable(enabled = !state.busy && selectedChip != null, role = Role.Button) {
                        onAction(OnboardingAction.ClearChallengeSlot(slotIndex))
                    }
                    .semantics {
                        contentDescription = if (selectedChip != null) clearLabel else slotLabel
                    }
                    .padding(horizontal = halfGap, vertical = halfGap)
                    .testTag("challenge-slot-" + slotIndex.toString()),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    slotLabel,
                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                    color = if (mismatched) theme.danger else theme.secondary
                )
                if (selectedChip != null) {
                    LtrSecretSlotWord(selectedChip, drawChallengeChip, error = mismatched)
                } else {
                    Text(
                        EMPTY_SLOT_MARK,
                        style = MaterialTheme.typography.bodyLarge,
                        color = theme.secondary
                    )
                }
            }
        }
    }
    val columns = CHALLENGE_CHIP_COLUMNS
    val rows = (state.challengeChipCount + columns - 1) / columns
    Column(Modifier.fillMaxWidth().testTag("challenge-chips"), verticalArrangement = Arrangement.spacedBy(halfGap)) {
        for (row in 0 until rows) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(halfGap)) {
                for (col in 0 until columns) {
                    val chipIndex = row * columns + col
                    if (chipIndex < state.challengeChipCount) {
                        val selected = chipIndex in state.challengeSelectedChips
                        LtrSecretWordChip(
                            index = chipIndex,
                            selected = selected,
                            enabled = !state.busy,
                            draw = drawChallengeChip,
                            onClick = { onAction(OnboardingAction.SelectChallengeChip(chipIndex)) },
                            modifier = Modifier.weight(1f),
                            accessibilityLabel = stringResource(R.string.ui_challenge_chip_label, chipIndex + 1),
                            tag = "challenge-chip-" + chipIndex.toString()
                        )
                    } else {
                        Spacer(Modifier.weight(1f))
                    }
                }
            }
        }
    }
}

@Composable
internal fun ProtectPage(state: OnboardingState, entry: ProtectEntry, useManualCode: Boolean) {
    val theme = LocalRFTheme.current
    val shape = RoundedCornerShape(theme.radius_card.dp)
    if (state.biometricAvailable && !useManualCode) {
        Column(
            Modifier.fillMaxWidth()
                .clip(shape)
                .background(theme.surface)
                .border(dimensionResource(R.dimen.onboarding_border_stroke), theme.line, shape)
                .padding(theme.gap.dp)
                .testTag("protect-biometrics-card"),
            verticalArrangement = Arrangement.spacedBy((theme.gap * HALF).dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Box(
                Modifier.size(dimensionResource(R.dimen.onboarding_hero_tile))
                    .clip(RoundedCornerShape(theme.radius_card.dp))
                    .background(theme.primary.copy(alpha = HERO_BG_ALPHA)),
                contentAlignment = Alignment.Center
            ) {
                KitIcon("shield-check", dimensionResource(R.dimen.onboarding_hero_icon).value, theme.primary)
            }
            Text(
                stringResource(R.string.ui_protect_biometrics_title),
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                color = theme.text
            )
            Text(
                stringResource(R.string.ui_protect_biometrics_body),
                style = MaterialTheme.typography.bodyMedium,
                color = theme.secondary
            )
        }
    } else {
        Text(stringResource(R.string.ui_protect_code_intro), color = theme.secondary)
        AccountCodeField(
            entry.code,
            stringResource(R.string.ui_account_code),
            "account-code",
            enabled = !state.busy,
            helper = stringResource(R.string.ui_account_code_explanation),
            onEdited = entry::edited
        )
    }
}

private const val HALF = 0.5f
private const val HERO_BG_ALPHA = 0.12f
private const val CHALLENGE_CHIP_COLUMNS = 3
private const val EMPTY_SLOT_MARK = "-"

internal tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

internal tailrec fun Context.findFragmentActivity(): FragmentActivity? = when (this) {
    is FragmentActivity -> this
    is ContextWrapper -> baseContext.findFragmentActivity()
    else -> null
}

/** Recovery secrets stay in these buffers. Confirm reads them once and erases them. */
class RecoveryEntry {
    val phrase = ErasableBuffer()
    val code = ErasableBuffer()
    var revision by mutableIntStateOf(0)
        private set

    fun edited() {
        revision++
    }

    fun ready(): Boolean {
        val tick = revision
        return tick >= 0 && !phrase.isBlank() && AccountCode.complete(code.owned())
    }
}

/**
 * Phrase recovery of an account whose data is on this phone. Without a started recovery it lists the local accounts; a
 * refusal about one of them is drawn directly under its row and names it. With a started recovery it names that account
 * (name or "Account", the short id line and "Locked" when it is locked, unless [showAccount] is false because
 * the caller shows it), opens on the neutral instruction (recovery needs the phrase and the current account code) and the
 * caution, both plain secondary text, and asks for the phrase and the code. There is no fingerprint to compare: the account
 * fingerprint (left to right) is only inside the collapsed "Technical details".
 */
@Composable
internal fun RecoverPage(state: OnboardingState, entry: RecoveryEntry, onAction: (OnboardingAction) -> Unit, showAccount: Boolean = true) {
    val recovery = state.recovery
    if (recovery == null) {
        if (state.accountsLoaded && state.accounts.isEmpty()) {
            Text(stringResource(R.string.ui_recover_no_local_account))
            return
        }
        Text(stringResource(R.string.ui_recover_choose_account))
        val refused = state.notice?.takeIf { it.drawnInChooser(state) }
        for (account in state.accounts) {
            val begin = { onAction(OnboardingAction.BeginRecover(account.id)) }
            // The account list's row with a compact "Recover": the name and short id keep the width, the action its own.
            val here = refused?.takeIf { it.accountId == account.id }
            RefusalGroup(here) {
                AccountListRow(
                    account,
                    { if (!state.busy) begin() },
                    "recover-row-" + account.id,
                    KitRowAction(stringResource(R.string.ui_recover), begin, enabled = !state.busy, tag = "recover-" + account.id)
                )
                here?.let { StatusLine(it.message.render(), tag = "recovery-notice", announce = it) }
            }
        }
        return
    }
    if (showAccount) {
        val account = state.accounts.firstOrNull { it.id == recovery.accountId }
        AccountIdentity(
            account?.label,
            status = if (account?.unlocked == false) stringResource(R.string.ui_locked) else null,
            accountId = recovery.accountId,
            nameTag = "recovery-account-name"
        )
    }
    val secondary = LocalRFTheme.current.secondary
    val activity = LocalContext.current.findActivity()
    Text(stringResource(R.string.ui_recover_requirements), color = secondary, modifier = Modifier.testTag("recovery-instruction"))
    Text(stringResource(R.string.ui_recover_caution), color = secondary, modifier = Modifier.testTag("recovery-caution"))
    if (state.credentialStoreAvailable && activity != null) {
        KitButton(
            stringResource(R.string.ui_password_manager_fill),
            { onAction(OnboardingAction.FillRecoveryFromPasswordManager(activity, entry.phrase)) },
            Modifier.fillMaxWidth(),
            kind = KitButtonKind.Secondary,
            enabled = !state.busy,
            tag = "recovery-fill-password-manager"
        )
    }
    ErasableSecretField(
        entry.phrase,
        stringResource(R.string.ui_recovery_phrase),
        "recovery-phrase-entry",
        enabled = !state.busy,
        password = true,
        limit = 400,
        showToggle = true,
        asciiKeyboard = true,
        wrapShown = true,
        onEdited = entry::edited
    )
    AccountCodeField(
        entry.code,
        stringResource(R.string.ui_account_code),
        "recovery-code",
        enabled = !state.busy,
        helper = stringResource(R.string.ui_account_code_explanation),
        onEdited = entry::edited
    )
    var details by remember(recovery.accountId) { mutableStateOf(false) }
    KitButton(
        stringResource(R.string.ui_technical_details),
        { details = !details },
        kind = KitButtonKind.Text,
        tag = "recovery-details-toggle"
    )
    if (details) {
        Column(Modifier.testTag("recovery-details"), verticalArrangement = Arrangement.spacedBy((LocalRFTheme.current.gap * .5f).dp)) {
            Text(stringResource(R.string.ui_account_fingerprint), style = MaterialTheme.typography.labelLarge)
            LtrCode(recovery.anchor, groupSize = 4, tag = "recovery-anchor")
        }
    }
}

@Composable
internal fun CreatedAccountPage(state: OnboardingState) {
    Text(stringResource(R.string.ui_account_created_detail))
    state.createdNetworking?.let { networking ->
        Text(
            stringResource(
                when (networking) {
                    CreatedNetworking.CONNECTING -> R.string.ui_created_network_connecting
                    CreatedNetworking.LIVE -> R.string.ui_created_network_connected
                    CreatedNetworking.NOT_CONFIRMED -> R.string.ui_created_network_not_confirmed
                }
            ),
            color = LocalRFTheme.current.secondary,
            modifier = Modifier.testTag("created-networking")
        )
    }
}
