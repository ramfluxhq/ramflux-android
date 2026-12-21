// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.onboarding
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import org.ramflux.data.BiometricPromptCopy
import org.ramflux.data.shortAccountId
import org.ramflux.designsystem.LocalRFTheme
import org.ramflux.designsystem.kit.*
import org.ramflux.designsystem.render
import org.ramflux.feature.onboarding.impl.R

/**
 * Rendering only. State and all actions are supplied by the feature owner. The caller owns window insets
 * (including the keyboard) and the width cap; the screen fills the space it is given.
 */
@Composable
fun OnboardingScreen(
    state: OnboardingState,
    onAction: (OnboardingAction) -> Unit,
    modifier: Modifier = Modifier,
    drawPhrase: (Int, (CharArray) -> Unit) -> Unit = { _, _ -> },
    drawChallengeChip: (Int, (CharArray) -> Unit) -> Unit = { _, _ -> },
    /** The welcome page opens with the setup choices shown (from a lock page's "Add another account"). */
    openAdd: Boolean = false,
    /** True when pushed onto a navigation stack so root pages (`START`/`WELCOME`/`LOCAL_UNLOCK`) draw a back arrow. */
    showRootBack: Boolean = false
) {
    val theme = LocalRFTheme.current
    val challenge = remember { ChallengeEntry() }
    val protect = remember { ProtectEntry() }
    val unlockCode = remember { ErasableBuffer() }
    val recovery = remember { RecoveryEntry() }
    val recoveryDeletePhrase = remember { ErasableBuffer() }
    var recoveryDeletePhraseReady by remember { mutableStateOf(false) }
    val defaultDeviceName = remember {
        org.ramflux.data.defaultPairingDeviceName(android.os.Build.MANUFACTURER, android.os.Build.MODEL)
    }
    val pairJoin = remember { PairJoinEntry(defaultDeviceName) }
    var protectManualCode by remember(state.page, state.biometricAvailable) { mutableStateOf(!state.biometricAvailable) }
    DisposableEffect(state.page) {
        onDispose {
            if (state.page == OnboardingPage.PAIR) pairJoin.clear()
            if (state.page == OnboardingPage.PROTECT) protect.clear()
            if (state.page == OnboardingPage.DELETE_WITH_RECOVERY) {
                recoveryDeletePhrase.clear()
                recoveryDeletePhraseReady = false
            }
        }
    }
    Scaffold(modifier = modifier.testTag("onboarding-window"), contentWindowInsets = WindowInsets(0, 0, 0, 0)) { insets ->
        // The keyboard never covers the helper or the button: the body scrolls above it and the footer rides on it.
        val frame = Modifier.fillMaxSize().padding(insets).consumeWindowInsets(insets).imePadding()
        if (state.page == OnboardingPage.CREATE) {
            CreateAccountPage(state, onAction, frame)
            return@Scaffold
        }
        if (state.page == OnboardingPage.LOCAL_UNLOCK && state.sessionReady) {
            LocalUnlockPage(state, unlockCode, onAction, frame, showRootBack = showRootBack)
            return@Scaffold
        }
        Box(frame, contentAlignment = Alignment.TopCenter) {
            if (state.page == OnboardingPage.CHALLENGE && state.confirmCancelChallenge) {
                KitConfirmDialog(
                    title = stringResource(R.string.ui_challenge_cancel_title),
                    body = stringResource(R.string.ui_challenge_cancel_body),
                    confirm = stringResource(R.string.ui_challenge_cancel_confirm),
                    dismiss = stringResource(R.string.ui_challenge_cancel_stay),
                    onConfirm = { onAction(OnboardingAction.ConfirmCancelChallenge) },
                    onDismiss = { onAction(OnboardingAction.DismissCancelChallenge) },
                    tag = "challenge-cancel-dialog",
                    destructive = true
                )
            }
            Column(Modifier.fillMaxSize()) {
                val subtitle = stringResource(R.string.ui_your_identity_your_connections)
                // A returning user (accounts on this device) sees "Your accounts" and no onboarding welcome or tagline; a
                // recovery page about one chosen account is titled "Recover this account".
                val returning = state.accounts.isNotEmpty() && state.page.isWelcome
                val title = when {
                    state.page == OnboardingPage.RECOVER && state.recovery != null -> stringResource(R.string.app_lock_recover_title)
                    returning -> stringResource(R.string.ui_your_accounts)
                    else -> state.page.title.render()
                }
                // The account list and the recovery pages use the lock family's 480 dp form column.
                val narrow = returning || state.page == OnboardingPage.RECOVER
                val showBack = when {
                    state.page == OnboardingPage.CREATED -> false
                    state.page.isRoot -> showRootBack
                    else -> true
                }
                Box(Modifier.testTag("onboarding-header")) {
                    KitPageHeader(
                        title,
                        // The created account is reached by Continue only; going back into the finished ceremony is not offered.
                        // Pushed routes (showRootBack) draw a back control even on welcome/start roots.
                        onBack = if (showBack) ({ onAction(OnboardingAction.Back) }) else null
                    )
                }
                // The subtitle scrolls with the body, so at large font scales in short windows the fixed header and
                // the actions keep their full height.
                Column(
                    Modifier.weight(1f).fillMaxWidth().testTag("onboarding-body").verticalScroll(rememberScrollState()),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Column(
                        (if (narrow) Modifier.kitFormColumn() else Modifier.fillMaxWidth()).padding(theme.gap.dp),
                        verticalArrangement = Arrangement.spacedBy(theme.gap.dp)
                    ) {
                        // The tagline belongs to welcome/start roots only, never on inner pages or the returning account list.
                        if (state.page.isWelcome && !returning) {
                            Text(subtitle, color = theme.secondary, modifier = Modifier.testTag("onboarding-tagline"))
                        }
                        if (state.busy) {
                            KitEmpty(
                                "loader-circle",
                                stringResource(R.string.ui_please_wait),
                                state.busyMessage?.render() ?: stringResource(R.string.ui_checking_the_current_state),
                                tag = "onboarding-busy"
                            )
                        }
                        val inlineChallengeNotice = state.page == OnboardingPage.CHALLENGE && state.challengeChipCount > 0
                        state.notice?.takeIf { state.page != OnboardingPage.RECOVER && !inlineChallengeNotice }?.let { notice ->
                            KitEmpty(
                                if (notice.kind == OnboardingNoticeKind.UNAVAILABLE) "info" else "circle-alert",
                                if (notice.kind == OnboardingNoticeKind.UNAVAILABLE) {
                                    stringResource(R.string.ui_not_available_yet)
                                } else {
                                    stringResource(R.string.ui_unable_to_continue)
                                },
                                notice.message.render()
                            )
                        }
                        if (state.sessionReady) {
                            when (state.page) {
                                OnboardingPage.START, OnboardingPage.CONTINUE, OnboardingPage.WELCOME, OnboardingPage.RESUME ->
                                    WelcomePage(state, onAction, openAdd)
                                OnboardingPage.CONNECTION, OnboardingPage.REPAIR -> {
                                    // Built-in node presets come first; picking one runs the ordinary inspection with its pin.
                                    if (state.builtinNodes.isNotEmpty()) Text(stringResource(R.string.ui_builtin_nodes))
                                    for (node in state.builtinNodes) {
                                        KitRow(
                                            node.label,
                                            { onAction(OnboardingAction.ChooseBuiltin(node.address)) },
                                            value = node.address,
                                            enabled = !state.busy,
                                            testTag = "builtin:" + node.address
                                        )
                                    }
                                    Text(stringResource(R.string.ui_saved_nodes))
                                    if (state.nodesLoaded && state.nodes.isEmpty()) Text(stringResource(R.string.ui_no_saved_nodes))
                                    for (node in state.nodes) {
                                        KitRow(
                                            node.url,
                                            { onAction(OnboardingAction.ChooseNode(node.id)) },
                                            icon = "server",
                                            value = if (node.builtin) stringResource(R.string.ui_n01_official_node) else null,
                                            enabled = !state.busy,
                                            trailingContent = { if (node.isDefault) Text(stringResource(R.string.ui_default)) },
                                            testTag = node.id
                                        )
                                    }
                                    KitButton(
                                        stringResource(R.string.ui_add_a_node),
                                        { onAction(OnboardingAction.Page(OnboardingPage.ADDRESS)) },
                                        enabled = !state.busy,
                                        tag = "add-node"
                                    )
                                }
                                OnboardingPage.DEFAULT_NODE -> state.selectedNode?.let { node ->
                                    Text(
                                        node.url,
                                        style = MaterialTheme.typography.titleMedium,
                                        modifier = Modifier.testTag("default-node-url")
                                    )
                                    if (node.builtin) {
                                        Text(stringResource(R.string.ui_n01_official_node), color = theme.secondary)
                                    }
                                    if (node.keyChanged || !node.enabled) {
                                        Text(
                                            stringResource(R.string.ui_this_node_cannot_be_selected_review_its_identity)
                                        )
                                    }
                                    KitButton(
                                        stringResource(R.string.ui_use_this_node),
                                        { onAction(OnboardingAction.UseNode) },
                                        enabled = !state.busy && !node.keyChanged && node.enabled,
                                        tag = "use-node"
                                    )
                                }
                                OnboardingPage.ADDRESS,
                                OnboardingPage.CONNECTION_FAILED,
                                OnboardingPage.OFFLINE,
                                OnboardingPage.REFUSED -> {
                                    Text(stringResource(R.string.ui_add_your_node), style = MaterialTheme.typography.titleLarge)
                                    Text(stringResource(R.string.ui_enter_its_https_address_you_will_review_the))
                                    state.operatorKeyIssue?.let {
                                        Text(stringResource(R.string.ui_operator_key_mismatch))
                                    }
                                    KitTextField(
                                        state.address,
                                        { onAction(OnboardingAction.Address(it)) },
                                        stringResource(R.string.ui_node_address),
                                        enabled = !state.busy,
                                        tag = "node-address"
                                    )
                                    // An operator key is optional: entered under Details it must match and pins as the operator's.
                                    var details by remember {
                                        mutableStateOf(
                                            state.operatorKey.isNotEmpty() || state.operatorKeyIssue != null
                                        )
                                    }
                                    KitButton(
                                        stringResource(R.string.ui_details),
                                        { details = !details },
                                        kind = KitButtonKind.Text,
                                        tag = "address-details-toggle"
                                    )
                                    if (details) {
                                        Text(stringResource(R.string.ui_operator_key_explanation))
                                        KitTextField(
                                            state.operatorKey,
                                            { onAction(OnboardingAction.OperatorKey(it)) },
                                            stringResource(R.string.ui_operator_key),
                                            enabled = !state.busy,
                                            tag = "operator-key"
                                        )
                                    }
                                }
                                OnboardingPage.IDENTITY, OnboardingPage.IDENTITY_CHANGED -> state.identity?.let {
                                    TrustNodePage(
                                        it,
                                        state.operatorKey.isNotBlank()
                                    )
                                }
                                OnboardingPage.CONFIRM -> {
                                    Text(stringResource(R.string.ui_entered_address), style = MaterialTheme.typography.labelLarge)
                                    Text(state.address)
                                    Text(stringResource(R.string.ui_address_to_verify), style = MaterialTheme.typography.labelLarge)
                                    Text(state.normalizedOrigin ?: stringResource(R.string.ui_return_to_edit_the_address))
                                    Text(stringResource(R.string.ui_only_the_https_origin_is_sent_paths_query))
                                }
                                OnboardingPage.SAVED -> {
                                    KitTipBar(
                                        stringResource(R.string.ui_node_saved_choose_it_from_your_saved_nodes),
                                        "circle-check",
                                        tag = "onboarding-node-saved"
                                    )
                                    if (state.accounts.isEmpty()) {
                                        KitButton(
                                            stringResource(R.string.ui_create_account),
                                            { onAction(OnboardingAction.Page(OnboardingPage.CREATE)) },
                                            enabled = !state.busy,
                                            tag = "saved-create-account"
                                        )
                                    } else {
                                        KitButton(
                                            stringResource(R.string.ui_done),
                                            { onAction(OnboardingAction.FinishConnection) },
                                            enabled = !state.busy,
                                            tag = "saved-done"
                                        )
                                    }
                                    if (state.selectedNode?.isDefault != true) {
                                        KitButton(
                                            stringResource(R.string.ui_use_as_default),
                                            { onAction(OnboardingAction.UseNode) },
                                            kind = KitButtonKind.Secondary,
                                            enabled = !state.busy && state.selectedNode != null,
                                            tag = "saved-use-default"
                                        )
                                    }
                                    KitButton(
                                        stringResource(R.string.ui_choose_a_saved_node),
                                        { onAction(OnboardingAction.Page(OnboardingPage.CONNECTION)) },
                                        kind = KitButtonKind.Secondary,
                                        enabled = !state.busy,
                                        tag = "choose-saved"
                                    )
                                }
                                OnboardingPage.SAVE_FAILED -> KitButton(
                                    stringResource(R.string.ui_review_saved_nodes),
                                    { onAction(OnboardingAction.Page(OnboardingPage.CONNECTION)) },
                                    kind = KitButtonKind.Secondary,
                                    enabled = !state.busy,
                                    tag = "review-nodes"
                                )
                                OnboardingPage.CHECKING, OnboardingPage.SAVING, OnboardingPage.CREATE -> Unit
                                OnboardingPage.PHRASE -> PhrasePage(state, drawPhrase, onAction)
                                OnboardingPage.CHALLENGE -> ChallengePage(state, challenge, drawChallengeChip, onAction)
                                OnboardingPage.PROTECT -> ProtectPage(state, protect, protectManualCode)
                                OnboardingPage.CREATED -> CreatedAccountPage(state)
                                // Drawn by LocalUnlockPage above.
                                OnboardingPage.LOCAL_UNLOCK -> Unit
                                OnboardingPage.RECOVER -> {
                                    RecoverPage(state, recovery, onAction)
                                    // A refusal (a wrong phrase, an expiry) is one status line, never a block: under the refused
                                    // account's row in the chooser (drawn by the chooser), else directly above the pinned Recover.
                                    state.notice?.takeUnless { it.drawnInChooser(state) }?.let {
                                        StatusLine(it.message.render(), tag = "recovery-notice", announce = it)
                                    }
                                }
                                OnboardingPage.PAIR -> PairJoinPage(state, pairJoin, onAction)
                                OnboardingPage.DELETE_WITH_RECOVERY -> RecoveryDeletePage(
                                    state,
                                    recoveryDeletePhrase,
                                    { recoveryDeletePhraseReady = !recoveryDeletePhrase.isBlank() },
                                    onAction
                                )
                            }
                        }
                    }
                }
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
                    Box(if (narrow) Modifier.kitFormColumn() else Modifier.fillMaxWidth()) {
                        OnboardingFooter(
                            state,
                            challenge,
                            protect,
                            protectManualCode,
                            { protectManualCode = it },
                            recovery,
                            recoveryDeletePhrase,
                            recoveryDeletePhraseReady,
                            { recoveryDeletePhraseReady = false },
                            pairJoin,
                            onAction
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun OnboardingFooter(
    state: OnboardingState,
    challenge: ChallengeEntry,
    protect: ProtectEntry,
    protectManualCode: Boolean,
    onProtectManualCode: (Boolean) -> Unit,
    recovery: RecoveryEntry,
    recoveryDeletePhrase: ErasableBuffer,
    recoveryDeletePhraseReady: Boolean,
    onClearRecoveryDeletePhrase: () -> Unit,
    pairJoin: PairJoinEntry,
    onAction: (OnboardingAction) -> Unit
) {
    val theme = LocalRFTheme.current
    val context = LocalContext.current
    val activity = remember(context) { context.findActivity() }
    val fragmentActivity = remember(context) { context.findFragmentActivity() }
    if (!state.sessionReady) return
    Column(
        Modifier.fillMaxWidth().testTag("onboarding-footer").padding(horizontal = theme.gap.dp, vertical = (theme.gap * .5f).dp),
        verticalArrangement = Arrangement.spacedBy((theme.gap * .5f).dp)
    ) {
        when (state.page) {
            OnboardingPage.ADDRESS, OnboardingPage.CONNECTION_FAILED, OnboardingPage.OFFLINE, OnboardingPage.REFUSED ->
                KitButton(
                    stringResource(R.string.ui_verify_node),
                    { onAction(OnboardingAction.ReviewAddress) },
                    enabled = !state.busy && state.address.isNotBlank(),
                    tag = "review-address"
                )
            // One back control per step: the header's back returns to the address.
            OnboardingPage.CONFIRM -> KitButton(
                stringResource(R.string.ui_verify_this_address),
                { onAction(OnboardingAction.Discover) },
                enabled = !state.busy && state.normalizedOrigin != null,
                tag = "verify-origin"
            )
            OnboardingPage.PHRASE -> {
                val showPasswordManager = state.credentialStoreAvailable && activity != null
                if (showPasswordManager) {
                    KitButton(
                        stringResource(R.string.ui_phrase_save_password_manager),
                        { onAction(OnboardingAction.SavePhraseToPasswordManager(activity)) },
                        Modifier.fillMaxWidth(),
                        enabled = !state.busy && state.phraseSlots != 0,
                        tag = "phrase-save-password-manager"
                    )
                }
                KitButton(
                    stringResource(R.string.ui_phrase_written_down),
                    { onAction(OnboardingAction.PhraseSaved) },
                    Modifier.fillMaxWidth(),
                    kind = if (showPasswordManager) KitButtonKind.Secondary else KitButtonKind.Primary,
                    enabled = !state.busy && state.phraseSlots != 0,
                    tag = "phrase-saved"
                )
            }
            OnboardingPage.CHALLENGE -> if (state.challengeChipCount > 0) {
                val allPicked = state.challengeSelectedChips.size == state.challengePositions.size &&
                    state.challengeSelectedChips.none { it == null }
                KitButton(
                    stringResource(R.string.ui_challenge_verify),
                    { onAction(OnboardingAction.VerifyChallengeWords) },
                    Modifier.fillMaxWidth(),
                    enabled = !state.busy && allPicked,
                    tag = "verify-challenge"
                )
            } else {
                KitButton(
                    stringResource(R.string.ui_create_account),
                    { onAction(OnboardingAction.ConfirmChallenge(challenge.words, challenge.code)) },
                    enabled = !state.busy && challenge.ready(state.challengePositions.size),
                    tag = "confirm-account"
                )
            }
            OnboardingPage.PROTECT -> if (state.protectCeremonyExpired) {
                KitButton(
                    stringResource(R.string.ui_start_again),
                    { onAction(OnboardingAction.RestartCreate) },
                    Modifier.fillMaxWidth(),
                    enabled = !state.busy,
                    tag = "protect-start-again"
                )
            } else if (state.biometricAvailable && !protectManualCode && fragmentActivity != null) {
                val promptTitle = stringResource(R.string.ui_biometric_prompt_protect_title)
                val promptSubtitle = stringResource(R.string.ui_biometric_prompt_protect_subtitle)
                val promptNegative = stringResource(R.string.ui_biometric_prompt_negative)
                KitButton(
                    stringResource(R.string.ui_protect_with_biometrics),
                    {
                        onAction(
                            OnboardingAction.ProtectWithBiometrics(
                                fragmentActivity,
                                BiometricPromptCopy(promptTitle, promptSubtitle, promptNegative)
                            )
                        )
                    },
                    Modifier.fillMaxWidth(),
                    enabled = !state.busy,
                    tag = "protect-biometrics"
                )
                KitButton(
                    stringResource(R.string.ui_protect_use_code),
                    { onProtectManualCode(true) },
                    Modifier.fillMaxWidth(),
                    kind = KitButtonKind.Secondary,
                    enabled = !state.busy,
                    tag = "protect-use-code"
                )
            } else {
                KitButton(
                    stringResource(R.string.ui_create_account),
                    { onAction(OnboardingAction.ProtectWithAccountCode(protect.code, protect.repeat)) },
                    Modifier.fillMaxWidth(),
                    enabled = !state.busy && protect.ready(),
                    tag = "confirm-account"
                )
                if (state.biometricAvailable && fragmentActivity != null) {
                    KitButton(
                        stringResource(R.string.ui_protect_use_biometrics_instead),
                        { onProtectManualCode(false) },
                        Modifier.fillMaxWidth(),
                        kind = KitButtonKind.Text,
                        enabled = !state.busy,
                        tag = "protect-use-biometrics",
                        tagTarget = true
                    )
                }
            }
            OnboardingPage.RECOVER -> if (state.recovery != null) {
                KitButton(
                    stringResource(R.string.ui_recover_account_action),
                    { onAction(OnboardingAction.ConfirmRecover(recovery.phrase, recovery.code)) },
                    enabled = !state.busy && recovery.ready(),
                    tag = "confirm-recovery"
                )
            }
            OnboardingPage.DELETE_WITH_RECOVERY -> if (state.recoveryDeleteDone) {
                KitButton(
                    stringResource(R.string.ui_done),
                    { onAction(OnboardingAction.Back) },
                    Modifier.fillMaxWidth(),
                    enabled = !state.busy,
                    tag = "recovery-delete-done"
                )
            } else {
                val hasNode = (
                    state.recoveryDeleteNodeId
                        ?: state.nodes.firstOrNull { it.isDefault }?.id
                        ?: state.nodes.firstOrNull()?.id
                    ) != null
                Row(horizontalArrangement = Arrangement.spacedBy(theme.gap.dp)) {
                    KitButton(
                        stringResource(R.string.ui_cancel),
                        {
                            recoveryDeletePhrase.clear()
                            onClearRecoveryDeletePhrase()
                            onAction(OnboardingAction.Back)
                        },
                        Modifier.weight(1f),
                        kind = KitButtonKind.Secondary,
                        enabled = !state.busy,
                        tag = "recovery-delete-cancel"
                    )
                    KitButton(
                        stringResource(R.string.ui_delete_recovery_confirm),
                        {
                            onClearRecoveryDeletePhrase()
                            onAction(OnboardingAction.SubmitRecoveryDelete(recoveryDeletePhrase))
                        },
                        Modifier.weight(1f),
                        kind = KitButtonKind.Destructive,
                        enabled = !state.busy && hasNode && recoveryDeletePhraseReady,
                        tag = "recovery-delete-submit"
                    )
                }
            }
            OnboardingPage.CREATED -> KitButton(
                stringResource(R.string.ui_continue_into_the_account),
                { onAction(OnboardingAction.ContinueCreated) },
                enabled = !state.busy && state.createdAccountId != null,
                tag = "continue-created"
            )
            OnboardingPage.PAIR -> when (state.pairing.step) {
                JoinPairingStep.FORM -> KitButton(
                    stringResource(R.string.ui_pair_join_action),
                    {
                        val deviceName = pairJoin.deviceName.trim().ifBlank {
                            org.ramflux.data.defaultPairingDeviceName(android.os.Build.MANUFACTURER, android.os.Build.MODEL)
                        }
                        onAction(OnboardingAction.SubmitJoinPairing(pairJoin.token, pairJoin.code, deviceName, pairJoin.repeat))
                    },
                    enabled = !state.busy && pairJoin.ready(),
                    tag = "join-pair-submit"
                )
                JoinPairingStep.COMPARE -> {
                    KitButton(
                        stringResource(R.string.ui_pair_sas_match),
                        { onAction(OnboardingAction.ConfirmJoinSas(true)) },
                        enabled = !state.busy,
                        tag = "join-pair-match"
                    )
                    KitButton(
                        stringResource(R.string.ui_pair_sas_no_match),
                        { onAction(OnboardingAction.ConfirmJoinSas(false)) },
                        kind = KitButtonKind.Secondary,
                        enabled = !state.busy,
                        tag = "join-pair-no-match"
                    )
                }
                JoinPairingStep.WAITING, JoinPairingStep.COMPLETING -> if (state.pairing.canCancel) {
                    KitButton(
                        stringResource(R.string.ui_cancel),
                        { onAction(OnboardingAction.CancelJoinPairing) },
                        kind = KitButtonKind.Secondary,
                        enabled = !state.busy,
                        tag = "join-pair-cancel"
                    )
                }
                JoinPairingStep.COMPLETED -> KitButton(
                    stringResource(R.string.ui_continue_into_the_account),
                    { onAction(OnboardingAction.ContinueJoined) },
                    enabled = !state.busy && state.pairing.accountId != null,
                    tag = "join-pair-continue"
                )
                JoinPairingStep.ENDED -> KitButton(
                    stringResource(R.string.ui_pair_try_again),
                    {
                        pairJoin.clear()
                        onAction(OnboardingAction.CancelJoinPairing)
                    },
                    kind = KitButtonKind.Secondary,
                    enabled = !state.busy,
                    tag = "join-pair-retry"
                )
            }
            OnboardingPage.IDENTITY, OnboardingPage.IDENTITY_CHANGED -> {
                val identity = state.identity
                if (identity?.alreadyTrusted == true) {
                    // Already pinned with this key: nothing to trust again.
                    KitButton(
                        stringResource(R.string.ui_use_this_node),
                        { onAction(OnboardingAction.ChooseNode(identity.id)) },
                        enabled = !state.busy,
                        tag = "use-trusted-node"
                    )
                } else if (identity?.keyChanged == true && state.operatorKey.isNotBlank()) {
                    // The entered operator key matches the new key: trusting it pins as "operator".
                    KitButton(
                        stringResource(R.string.ui_trust_new_key),
                        { onAction(OnboardingAction.Confirm) },
                        enabled = !state.busy,
                        kind = KitButtonKind.Destructive,
                        tag = "trust-new-key"
                    )
                } else if (identity?.keyChanged == true) {
                    // A changed key: the only way on is the operator key.
                    KitButton(
                        stringResource(R.string.ui_enter_operator_key),
                        { onAction(OnboardingAction.Page(OnboardingPage.ADDRESS)) },
                        enabled = !state.busy,
                        tag = "enter-operator-key"
                    )
                } else {
                    KitButton(
                        stringResource(R.string.ui_trust_this_node),
                        { onAction(OnboardingAction.Confirm) },
                        enabled = !state.busy && identity != null,
                        tag = "confirm-node"
                    )
                }
                KitButton(
                    stringResource(R.string.ui_cancel),
                    { onAction(OnboardingAction.Back) },
                    Modifier.fillMaxWidth(),
                    kind = KitButtonKind.Text,
                    tag = "cancel-node"
                )
            }
            else -> Unit
        }
    }
}

/**
 * A locked account's own lock page outside the cover: a row's lock page from "Your accounts" or the
 * unlock page an entry opens. It is the cover's unlock layout (one layout for one state: the account row, the instruction,
 * the code field, one status line and Unlock, centred and capped like the cover), with no welcome title or tagline. A row's
 * page adds a top bar back arrow and the quiet "Back to accounts" under Unlock, both returning to the list; system back does
 * the same.
 */
@Composable
private fun LocalUnlockPage(
    state: OnboardingState,
    code: ErasableBuffer,
    onAction: (OnboardingAction) -> Unit,
    modifier: Modifier,
    showRootBack: Boolean = false
) {
    val theme = LocalRFTheme.current
    val back = { onAction(OnboardingAction.Back) }
    Column(modifier.fillMaxSize()) {
        if (state.unlockFromList || showRootBack) {
            KitPageHeader(
                "",
                onBack = back,
                backLabel = stringResource(if (state.unlockFromList) R.string.ui_back_to_accounts else R.string.ui_back),
                // Like the quiet link: no way back while an unlock is in flight.
                backEnabled = !state.busy,
                divider = false,
                tag = "unlock-header"
            )
        }
        LockFrame(Modifier.weight(1f).padding(theme.gap.dp)) {
            Column(verticalArrangement = Arrangement.spacedBy(theme.gap.dp)) {
                AccountIdentity(
                    state.accounts.firstOrNull { it.id == state.unlockAccountId }?.label,
                    status = stringResource(R.string.ui_locked),
                    accountId = state.unlockAccountId,
                    nameTag = "unlock-account-name"
                )
                val waiting = state.unlockWaitSecs > 0L
                val context = LocalContext.current
                val fragmentActivity = remember(context) { context.findFragmentActivity() }
                val showBiometric = state.unlockBiometricAvailable && fragmentActivity != null && !waiting
                if (showBiometric) {
                    val promptTitle = stringResource(R.string.ui_biometric_prompt_unlock_title)
                    val promptSubtitle = stringResource(R.string.ui_biometric_prompt_unlock_subtitle)
                    val promptNegative = stringResource(R.string.ui_biometric_prompt_negative)
                    KitButton(
                        stringResource(R.string.ui_biometric_unlock),
                        {
                            onAction(
                                OnboardingAction.UnlockWithBiometrics(
                                    fragmentActivity,
                                    BiometricPromptCopy(promptTitle, promptSubtitle, promptNegative)
                                )
                            )
                        },
                        Modifier.fillMaxWidth(),
                        enabled = !state.busy,
                        tag = "unlock-biometric"
                    )
                }
                UnlockFormBody(
                    code,
                    "unlock-code",
                    enabled = !state.busy && !waiting,
                    // Retyping clears a wrong-code line, as on the cover; waits and other notices stay.
                    onEdited = { onAction(OnboardingAction.UnlockCodeEdited) },
                    statusKey = if (waiting) StatusEvent.Wait(state.unlockWaitStarts) else state.notice,
                    status = {
                        if (waiting) {
                            // The cover's wait line: the countdown ticks, the announcement is made once when it starts.
                            val wait = stringResource(
                                R.string.app_lock_countdown,
                                (state.unlockWaitSecs / 60).toString().padStart(2, '0'),
                                (state.unlockWaitSecs % 60).toString().padStart(2, '0')
                            )
                            StatusLine(stringResource(R.string.app_lock_wait, wait), tag = "unlock-wait", announce = state.unlockWaitStarts)
                        } else {
                            state.notice?.let { StatusLine(it.message.render(), tag = "unlock-notice", announce = it) }
                        }
                    },
                    unlockTag = "unlock-account",
                    onUnlock = { onAction(OnboardingAction.SubmitUnlock(code)) },
                    unlockKind = if (showBiometric) KitButtonKind.Secondary else KitButtonKind.Primary
                )
                val recoverable = state.recoverAccountId
                if (recoverable != null) {
                    KitButton(
                        stringResource(R.string.ui_recover_with_phrase),
                        { onAction(OnboardingAction.BeginRecover(recoverable)) },
                        kind = KitButtonKind.Secondary,
                        enabled = !state.busy,
                        tag = "recover-locked"
                    )
                } else {
                    // Early recovery before the attempts are used up: the same recovery, under Unlock.
                    state.unlockAccountId?.let { id -> RecoverEarly(enabled = !state.busy) { onAction(OnboardingAction.BeginRecover(id)) } }
                }
                state.forgetAccountId?.let { id ->
                    // One tap never removes an account: the button opens the confirmation.
                    var confirming by remember(id) { mutableStateOf(false) }
                    if (confirming) {
                        RemoveAccountDialog(
                            accountName = state.accounts.firstOrNull { it.id == id }?.label,
                            accountId = id,
                            busy = state.busy,
                            failed = false,
                            onConfirm = {
                                confirming = false
                                onAction(OnboardingAction.ForgetAccount(id))
                            },
                            onDismiss = { confirming = false }
                        )
                    }
                    KitButton(
                        stringResource(R.string.ui_forget_account_on_device),
                        { confirming = true },
                        kind = KitButtonKind.Secondary,
                        enabled = !state.busy,
                        tag = "forget-account"
                    )
                }
                if (state.unlockFromList) {
                    // Placed like the single lock page's "Add another account": the quiet link directly under the actions.
                    KitButton(
                        stringResource(R.string.ui_back_to_accounts),
                        back,
                        Modifier.fillMaxWidth(),
                        kind = KitButtonKind.Text,
                        enabled = !state.busy,
                        tag = "back-to-accounts"
                    )
                }
            }
        }
    }
}

/** The welcome roots: with accounts on this device they are the returning user's account list. */
private val OnboardingPage.isWelcome: Boolean
    get() = this == OnboardingPage.START || this == OnboardingPage.CONTINUE || this == OnboardingPage.WELCOME ||
        this == OnboardingPage.RESUME

/** A refusal about one account while the chooser is shown is drawn by the chooser, under that account's row. */
internal fun OnboardingNotice.drawnInChooser(state: OnboardingState): Boolean =
    state.recovery == null && accountId != null && state.accounts.any { it.id == accountId }

/** The pages that are roots of the flow or the lock page: they draw no back control in their header. */
private val OnboardingPage.isRoot: Boolean
    get() = when (this) {
        OnboardingPage.START, OnboardingPage.CONTINUE, OnboardingPage.WELCOME, OnboardingPage.RESUME,
        OnboardingPage.LOCAL_UNLOCK, OnboardingPage.CREATED -> true
        else -> false
    }

/**
 * The welcome page. With accounts on this device it opens with "Your accounts" (a locked row opens its lock page) and one
 * secondary "Add another account" that reveals the setup choices; the connection button is primary only without an account.
 */
@Composable
private fun WelcomePage(state: OnboardingState, onAction: (OnboardingAction) -> Unit, openAdd: Boolean) {
    val hasAccounts = state.accounts.isNotEmpty()
    var adding by remember { mutableStateOf(openAdd) }
    if (hasAccounts) {
        // The header reads "Your accounts"; the card carries the section's tag.
        KitSectionCard(Modifier.fillMaxWidth().testTag("accounts-section")) {
            state.accounts.forEachIndexed { index, account ->
                // The whole row opens the account, or its lock page when it is locked.
                AccountListRow(
                    account,
                    { if (!state.busy) onAction(OnboardingAction.SelectAccount(account.id)) },
                    account.id,
                    divider = index < state.accounts.lastIndex
                )
            }
        }
    } else {
        Text(
            stringResource(R.string.ui_private_conversations_an_identity_you_control),
            style = MaterialTheme.typography.headlineMedium
        )
        Text(stringResource(R.string.ui_connect_to_a_node_then_create_or_open))
        if (state.accountsLoaded) Text(stringResource(R.string.ui_no_accounts_are_saved_on_this_device))
    }
    if (hasAccounts && !adding) {
        KitButton(
            stringResource(R.string.ui_add_another_account),
            { adding = true },
            kind = KitButtonKind.Secondary,
            enabled = !state.busy,
            tag = "add-account"
        )
    }
    if (!hasAccounts || adding) {
        KitButton(
            stringResource(R.string.ui_set_up_a_connection),
            { onAction(OnboardingAction.Page(OnboardingPage.CONNECTION)) },
            kind = if (hasAccounts) KitButtonKind.Secondary else KitButtonKind.Primary,
            enabled = !state.busy,
            tag = "connect"
        )
        val targets = buildList {
            add(OnboardingPage.CREATE to stringResource(R.string.ui_create_account))
            add(OnboardingPage.PAIR to stringResource(R.string.ui_link_a_device))
            if (hasAccounts) add(OnboardingPage.RECOVER to stringResource(R.string.ui_recover_account))
        }
        for ((target, label) in targets) {
            KitButton(
                label,
                { onAction(OnboardingAction.Page(target)) },
                kind = KitButtonKind.Secondary,
                enabled = !state.busy,
                tag = target.name
            )
        }
        KitButton(
            stringResource(R.string.backup_restore_title),
            { onAction(OnboardingAction.RestoreBackup) },
            kind = KitButtonKind.Secondary,
            enabled = !state.busy,
            tag = "restore-backup"
        )
        KitButton(
            stringResource(R.string.ui_delete_recovery_entry),
            { onAction(OnboardingAction.Page(OnboardingPage.DELETE_WITH_RECOVERY)) },
            kind = KitButtonKind.Text,
            enabled = !state.busy,
            tag = "delete-with-recovery"
        )
    }
    OnboardingLegalLinks()
}

@Composable
private fun RecoveryDeletePage(
    state: OnboardingState,
    phrase: ErasableBuffer,
    onPhraseEdited: () -> Unit,
    onAction: (OnboardingAction) -> Unit
) {
    val theme = LocalRFTheme.current
    if (state.recoveryDeleteDone) {
        KitTipBar(
            stringResource(R.string.ui_delete_recovery_done),
            "circle-check",
            Modifier.testTag("recovery-delete-complete")
        )
        return
    }
    KitSecurityWarning(
        stringResource(R.string.ui_delete_recovery_title),
        stringResource(R.string.ui_delete_recovery_facts),
        KitWarningTone.Danger
    )
    val selectedId = state.recoveryDeleteNodeId
        ?: state.nodes.firstOrNull { it.isDefault }?.id
        ?: state.nodes.firstOrNull()?.id
    if (state.nodes.isNotEmpty()) {
        Text(stringResource(R.string.ui_delete_recovery_node_label), color = theme.secondary)
        KitSectionCard(Modifier.fillMaxWidth().testTag("recovery-delete-nodes")) {
            state.nodes.forEachIndexed { index, node ->
                KitRow(
                    node.url,
                    { onAction(OnboardingAction.SelectRecoveryDeleteNode(node.id)) },
                    icon = "server",
                    trailing = if (node.id == selectedId) KitRowTrailing.Check else KitRowTrailing.None,
                    enabled = !state.busy,
                    divider = index < state.nodes.lastIndex,
                    testTag = "recovery-delete-node:" + node.id
                )
            }
        }
    } else {
        KitButton(
            stringResource(R.string.ui_set_up_a_connection),
            { onAction(OnboardingAction.Page(OnboardingPage.CONNECTION)) },
            Modifier.fillMaxWidth(),
            kind = KitButtonKind.Secondary,
            enabled = !state.busy,
            tag = "recovery-delete-setup-node"
        )
    }
    ErasableSecretField(
        buffer = phrase,
        label = stringResource(R.string.ui_delete_recovery_phrase_label),
        fieldTag = "recovery-delete-phrase",
        enabled = !state.busy,
        password = true,
        limit = 400,
        showToggle = true,
        asciiKeyboard = true,
        wrapShown = true,
        onEdited = onPhraseEdited
    )
}

/**
 * One account on this device, the same row wherever accounts are listed ("Your accounts", the recovery chooser): the avatar,
 * the name or "Account" on one line (two at large text) with an ellipsis, the short id line (monospaced) always shown, the
 * state when locked in the secondary tone, and the chevron of a row that opens a page. An optional compact [action] (the
 * chooser's "Recover") replaces the chevron; the kit row keeps it beside the text or drops it under the text, never over a
 * starved name, and the state then takes its own line under the short id, so the end of the row holds the action alone.
 */
@Composable
internal fun AccountListRow(
    account: AccountItem,
    onClick: () -> Unit,
    testTag: String,
    action: KitRowAction? = null,
    divider: Boolean = true
) {
    val theme = LocalRFTheme.current
    val short = shortAccountId(account.id)
    val locked = if (account.unlocked) null else stringResource(R.string.ui_locked)
    val isActive = account.unlocked && account.active && action == null
    KitRow(
        account.label.ifBlank { stringResource(R.string.ui_account_name_fallback) },
        onClick,
        value = short,
        valueMono = true,
        detail = locked.takeIf { action != null },
        trailing = if (isActive) KitRowTrailing.Check else KitRowTrailing.Chevron,
        divider = divider,
        leading = { KitAccountAvatar(account.label.ifBlank { null }, account.id, 36f) },
        trailingContent = when {
            action == null && locked != null -> {
                { Text(locked, color = theme.secondary, style = MaterialTheme.typography.bodyMedium) }
            }
            isActive -> {
                {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy((theme.gap * .5f).dp)
                    ) {
                        Text(
                            stringResource(R.string.ui_account_active),
                            color = theme.primary,
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.testTag(testTag + "-active")
                        )
                        KitIcon("circle-check", ACCOUNT_ACTIVE_ICON, theme.primary)
                    }
                }
            }
            else -> null
        },
        chevronWithTrailing = !isActive,
        testTag = testTag,
        action = action,
        singleLineLabel = true
    )
}

private const val ACCOUNT_ACTIVE_ICON = 18f

/**
 * Trust this node (D-5): the node's name and address, a neutral status line and a collapsed "Details" disclosure with the
 * id, address and key fingerprint. Only a changed key uses the warning card.
 */
@Composable
private fun TrustNodePage(identity: IdentityFacts, viaOperatorKey: Boolean) {
    var details by remember { mutableStateOf(false) }
    val host = remember(identity.url) { runCatching { java.net.URI(identity.url).host }.getOrNull() ?: identity.url }
    Text(host, style = MaterialTheme.typography.headlineSmall, modifier = Modifier.testTag("node-name"))
    Text(identity.url, modifier = Modifier.testTag("node-address-line"))
    if (identity.keyChanged) {
        KitSecurityWarning(
            stringResource(R.string.ui_node_key_changed_title),
            stringResource(R.string.ui_node_key_changed_body),
            KitWarningTone.Danger
        )
    } else if (identity.alreadyTrusted) {
        Text(
            stringResource(R.string.ui_node_already_trusted),
            color = LocalRFTheme.current.secondary,
            modifier = Modifier.testTag("node-trust-status")
        )
    } else {
        // The operator-key line replaces the first-connection line (D-5.2).
        Text(
            stringResource(if (viaOperatorKey) R.string.ui_node_trust_confirmed else R.string.ui_node_trust_first),
            color = LocalRFTheme.current.secondary,
            modifier = Modifier.testTag("node-trust-status")
        )
    }
    KitButton(stringResource(R.string.ui_details), { details = !details }, kind = KitButtonKind.Text, tag = "node-details-toggle")
    if (details) {
        Column(Modifier.testTag("node-details"), verticalArrangement = Arrangement.spacedBy((LocalRFTheme.current.gap * .5f).dp)) {
            Text(identity.id, style = MaterialTheme.typography.bodySmall)
            Text(identity.url, style = MaterialTheme.typography.bodySmall)
            Text(identity.fingerprint, style = MaterialTheme.typography.bodySmall)
        }
    }
}
