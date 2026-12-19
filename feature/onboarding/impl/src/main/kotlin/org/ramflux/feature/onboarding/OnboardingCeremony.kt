// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.onboarding

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.ui.platform.LocalDensity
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
import org.ramflux.designsystem.kit.KitButtonSize
import org.ramflux.designsystem.kit.KitCheckbox
import org.ramflux.designsystem.kit.KitIcon
import org.ramflux.designsystem.kit.KitPageHeader
import org.ramflux.designsystem.kit.KitRow
import org.ramflux.designsystem.kit.KitRowAction
import org.ramflux.designsystem.kit.KitRowTrailing
import org.ramflux.designsystem.kit.KitSectionCard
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
    val nodeLabel = if (chosen == null || chosen.builtin) {
        stringResource(R.string.ui_n01_official_node)
    } else {
        chosen.url.ifEmpty { stringResource(R.string.ui_n01_official_node) }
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
            state.notice?.let { notice -> StatusLine(notice.message.render(), tag = "n01-notice", announce = notice) }
            KitTextField(
                state.displayName,
                { onAction(OnboardingAction.DisplayName(it)) },
                stringResource(R.string.ui_display_name),
                helper = stringResource(R.string.ui_n01_name_helper),
                enabled = !state.busy,
                tag = "display-name",
                imeAction = ImeAction.Done,
                onImeAction = {
                    if (state.sessionReady && !state.busy && state.displayName.isNotBlank() && state.termsAccepted) {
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
                    { onAction(OnboardingAction.Page(OnboardingPage.CONNECTION)) },
                    icon = "server",
                    value = stringResource(R.string.ui_n01_selected_node),
                    trailing = KitRowTrailing.Chevron,
                    enabled = !state.busy,
                    divider = false,
                    testTag = "n01-node"
                )
            }
            KitTipBar(stringResource(R.string.ui_n01_phrase_note), "pencil-line", tag = "n01-note")
            TermsAcceptanceBlock(state.termsAccepted, !state.busy) { accepted ->
                onAction(OnboardingAction.SetTermsAccepted(accepted))
            }
        }
        Column(Modifier.fillMaxWidth().padding(horizontal = theme.gap.dp, vertical = (theme.gap * .5f).dp)) {
            KitButton(
                stringResource(R.string.ui_n01_button),
                { onAction(OnboardingAction.BeginCreate) },
                Modifier.fillMaxWidth(),
                enabled = state.sessionReady && !state.busy && state.displayName.isNotBlank() && state.termsAccepted,
                loading = state.busy,
                tag = "begin-create"
            )
        }
    }
}

@Composable
private fun TermsAcceptanceBlock(
    accepted: Boolean,
    enabled: Boolean,
    onAcceptedChange: (Boolean) -> Unit
) {
    val theme = LocalRFTheme.current
    Column(verticalArrangement = Arrangement.spacedBy((theme.gap * HALF).dp)) {
        Row(
            Modifier
                .fillMaxWidth()
                .toggleable(
                    value = accepted,
                    enabled = enabled,
                    role = Role.Checkbox,
                    onValueChange = onAcceptedChange
                )
                .testTag("terms-accept"),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(theme.gap.dp)
        ) {
            KitCheckbox(
                checked = accepted,
                onChecked = onAcceptedChange,
                enabled = enabled,
                label = stringResource(R.string.ui_terms_accept_label)
            )
            Text(
                stringResource(R.string.ui_terms_accept_label),
                style = MaterialTheme.typography.bodyMedium,
                color = theme.text,
                modifier = Modifier.weight(1f)
            )
        }
        OnboardingLegalLinks()
    }
}

/** Non-blocking Terms of Use and Privacy Policy links shown across onboarding entry points. */
@Composable
internal fun OnboardingLegalLinks(
    modifier: Modifier = Modifier,
    centered: Boolean = false
) {
    val theme = LocalRFTheme.current
    val context = LocalContext.current
    FlowRow(
        modifier = modifier.fillMaxWidth().testTag("onboarding-legal-links"),
        horizontalArrangement = if (centered) {
            Arrangement.spacedBy(theme.gap.dp, Alignment.CenterHorizontally)
        } else {
            Arrangement.spacedBy(theme.gap.dp)
        },
        verticalArrangement = Arrangement.spacedBy((theme.gap * HALF).dp)
    ) {
        KitButton(
            stringResource(R.string.ui_terms_of_use),
            { openExternalUrl(context, TERMS_URL) },
            kind = KitButtonKind.Text,
            size = KitButtonSize.Compact,
            tag = "terms-link",
            tagTarget = true
        )
        KitButton(
            stringResource(R.string.ui_privacy_policy),
            { openExternalUrl(context, PRIVACY_URL) },
            kind = KitButtonKind.Text,
            size = KitButtonSize.Compact,
            tag = "privacy-link",
            tagTarget = true
        )
    }
}

private fun openExternalUrl(context: Context, url: String) {
    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    try {
        context.startActivity(intent)
    } catch (_: ActivityNotFoundException) {
        // No browser or handler installed to open the link.
    }
}

private const val TERMS_URL = "https://ramflux.org/terms.html"
private const val PRIVACY_URL = "https://ramflux.org/privacy.html"

/**
 * The one-time recovery phrase in a crisp 2-column × 12-row numbered (`01`..`24`) card grid.
 * Starts behind an interactive privacy veil on entry (in-place card replacement) so shoulder-surfers
 * cannot glimpse the phrase before the person explicitly taps Reveal. Words stay in borrowed [CharArray] buffers only.
 */
@Composable
internal fun PhrasePage(state: OnboardingState, drawPhrase: (Int, (CharArray) -> Unit) -> Unit, onAction: (OnboardingAction) -> Unit = {}) {
    val theme = LocalRFTheme.current
    val shape = RoundedCornerShape(theme.radius_card.dp)
    Text(stringResource(R.string.ui_write_down_the_recovery_phrase), color = theme.secondary)
    if (!state.phraseRevealed) {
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
                { onAction(OnboardingAction.RevealPhrase) },
                Modifier.fillMaxWidth(),
                kind = KitButtonKind.Secondary,
                enabled = !state.busy && state.phraseSlots > 0,
                tag = "phrase-reveal-toggle"
            )
        }
    } else {
        KitButton(
            stringResource(R.string.ui_phrase_hide),
            { onAction(OnboardingAction.ConcealPhrase) },
            Modifier.fillMaxWidth(),
            kind = KitButtonKind.Text,
            enabled = !state.busy,
            tag = "phrase-reveal-toggle",
            tagTarget = true
        )
        LtrSecretWordGrid(
            state.phraseSlots,
            revealed = true,
            draw = drawPhrase,
            modifier = Modifier.testTag("recovery-phrase"),
            tag = "phrase-word"
        )
    }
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

/** Local protection step account-code entry holder with repeat confirmation (erased on submit or leave). */
internal class ProtectEntry {
    val code = ErasableBuffer()
    val repeat = ErasableBuffer()
    var revision by mutableIntStateOf(0)
        private set

    fun edited() {
        revision++
    }

    fun isTrivial(): Boolean {
        val tick = revision
        val first = code.owned()
        return tick >= 0 && first.size == AccountCode.DIGITS && AccountCode.newCodeRefusal(first) != null
    }

    fun isMismatch(): Boolean {
        val tick = revision
        val first = code.owned()
        val second = repeat.owned()
        return tick >= 0 &&
            first.size == AccountCode.DIGITS &&
            AccountCode.newCodeRefusal(first) == null &&
            second.size == AccountCode.DIGITS &&
            !constantTimeEquals(first, second)
    }

    fun ready(): Boolean {
        val tick = revision
        val first = code.owned()
        val second = repeat.owned()
        return tick >= 0 &&
            AccountCode.complete(first) &&
            AccountCode.newCodeRefusal(first) == null &&
            second.size == AccountCode.DIGITS &&
            constantTimeEquals(first, second)
    }

    fun clear() {
        code.clear()
        repeat.clear()
        revision++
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
    Column(Modifier.fillMaxWidth().testTag("challenge-slots"), verticalArrangement = Arrangement.spacedBy(halfGap)) {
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
            Row(
                Modifier.fillMaxWidth()
                    .heightIn(min = dimensionResource(R.dimen.onboarding_touch_min))
                    .clip(slotShape)
                    .background(bg)
                    .border(borderWidth, borderColor, slotShape)
                    .clickable(enabled = !state.busy && selectedChip != null, role = Role.Button) {
                        onAction(OnboardingAction.ClearChallengeSlot(slotIndex))
                    }
                    .semantics {
                        contentDescription = if (selectedChip != null) clearLabel else slotLabel
                    }
                    .padding(horizontal = theme.gap.dp, vertical = halfGap)
                    .testTag("challenge-slot-" + slotIndex.toString()),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    slotLabel,
                    style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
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
    state.notice?.let { notice ->
        StatusLine(notice.message.render(), tag = "challenge-notice", announce = notice)
    }
    val columns = if (LocalDensity.current.fontScale >= CHALLENGE_LARGE_FONT_SCALE) {
        CHALLENGE_CHIP_COLUMNS_LARGE
    } else {
        CHALLENGE_CHIP_COLUMNS
    }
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
    if (state.phraseSavedToPasswordManager) {
        KitTipBar(
            stringResource(R.string.ui_phrase_saved_password_manager_tip),
            "shield-check",
            tag = "protect-password-manager-saved"
        )
    }
    if (state.protectCeremonyExpired) {
        Text(
            stringResource(R.string.ui_protect_ceremony_expired),
            color = theme.secondary,
            modifier = Modifier.testTag("protect-expired-note")
        )
        return
    }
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
            error = if (entry.isTrivial()) stringResource(R.string.ui_code_trivial) else null,
            helper = stringResource(R.string.ui_account_code_explanation),
            onEdited = entry::edited
        )
        AccountCodeField(
            entry.repeat,
            stringResource(R.string.ui_repeat_account_code),
            "account-code-repeat",
            enabled = !state.busy,
            error = if (entry.isMismatch()) stringResource(R.string.backup_code_mismatch) else null,
            onEdited = entry::edited
        )
    }
}

private const val HALF = 0.5f
private const val HERO_BG_ALPHA = 0.12f
private const val CHALLENGE_CHIP_COLUMNS = 3
private const val CHALLENGE_CHIP_COLUMNS_LARGE = 2
private const val CHALLENGE_LARGE_FONT_SCALE = 1.5f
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
            Text(stringResource(R.string.ui_recover_no_local_account), color = LocalRFTheme.current.secondary)
            KitSectionCard(Modifier.fillMaxWidth()) {
                KitRow(
                    stringResource(R.string.backup_restore_title),
                    { onAction(OnboardingAction.RestoreBackup) },
                    icon = "database-backup",
                    value = stringResource(R.string.ui_recover_restore_backup_detail),
                    enabled = !state.busy,
                    divider = false,
                    testTag = "recover-restore-backup"
                )
            }
        } else {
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
        }
        OnboardingLegalLinks()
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
    OnboardingLegalLinks()
}

@Composable
internal fun CreatedAccountPage(state: OnboardingState) {
    val theme = LocalRFTheme.current
    KitSectionCard(Modifier.fillMaxWidth().testTag("created-account-card")) {
        Column(
            Modifier.fillMaxWidth().padding(theme.gap.dp),
            verticalArrangement = Arrangement.spacedBy((theme.gap * HALF).dp)
        ) {
            val name = state.displayName.trim().ifBlank { stringResource(R.string.ui_account_name_fallback) }
            Text(
                name,
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                color = theme.text,
                modifier = Modifier.testTag("created-display-name")
            )
            Text(stringResource(R.string.ui_account_created_detail), color = theme.secondary)
            state.createdNetworking?.let { networking ->
                Text(
                    stringResource(
                        when (networking) {
                            CreatedNetworking.CONNECTING -> R.string.ui_created_network_connecting
                            CreatedNetworking.LIVE -> R.string.ui_created_network_connected
                            CreatedNetworking.NOT_CONFIRMED -> R.string.ui_created_network_not_confirmed
                        }
                    ),
                    color = theme.secondary,
                    modifier = Modifier.testTag("created-networking")
                )
            }
        }
    }
}
