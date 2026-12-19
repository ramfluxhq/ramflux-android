// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.onboarding

import androidx.activity.compose.BackHandler
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle

/** Host owns navigation callbacks; the feature never depends on another implementation. */
@Composable
fun OnboardingNavigation(
    onBack: () -> Unit,
    onAccountSelected: (String) -> Unit,
    modifier: Modifier = Modifier,
    onAccountCreated: (String) -> Unit = {},
    onRestoreBackup: () -> Unit = {},
    openCreate: Boolean = false,
    unlockId: String = "",
    recoverId: String = "",
    /** The welcome page opens with the setup choices shown. */
    openAdd: Boolean = false,
    openConnection: Boolean = false,
    /**
     * False when this flow is the root page of the app (the account list): back on its first
     * page is then the system's, which leaves the app, instead of [onBack].
     */
    handleRootBack: Boolean = true,
    vm: OnboardingViewModel = hiltViewModel(),
    openPair: Boolean = false,
    openRecover: Boolean = false,
    openDeleteWithRecovery: Boolean = false
) {
    val state by vm.state.collectAsStateWithLifecycle()
    LaunchedEffect(openCreate, unlockId, openConnection, openPair, openRecover, openDeleteWithRecovery) {
        if (openCreate || unlockId.isNotEmpty() || openConnection || openPair || openRecover || openDeleteWithRecovery) {
            vm.requestEntry(openCreate, unlockId, openConnection, openPair, openRecover, openDeleteWithRecovery)
        }
    }
    LaunchedEffect(recoverId) {
        if (recoverId.isNotEmpty()) vm.requestRecovery(recoverId)
    }
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { vm.onAction(OnboardingAction.LifecyclePaused) }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { vm.onAction(OnboardingAction.LifecycleStopped) }
    BackHandler(enabled = handleRootBack || state.page != OnboardingPage.START) { vm.onAction(OnboardingAction.Back) }
    LaunchedEffect(vm) {
        vm.events.collect { event ->
            when (event) {
                OnboardingEvent.Back -> onBack()
                is OnboardingEvent.RecoveryRefused -> Unit
                is OnboardingEvent.AccountSelected -> onAccountSelected(event.id)
                is OnboardingEvent.AccountCreated -> onAccountCreated(event.id)
                OnboardingEvent.RestoreBackup -> onRestoreBackup()
            }
        }
    }
    OnboardingScreen(
        state,
        vm::onAction,
        drawPhrase = vm::drawPhrase,
        drawChallengeChip = vm::drawChallengeChip,
        modifier = modifier,
        openAdd = openAdd,
        showRootBack = handleRootBack
    )
}
