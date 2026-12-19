// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.android.shell

import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation3.runtime.NavKey
import org.ramflux.designsystem.LocalRFTheme
import org.ramflux.feature.onboarding.OnboardingNavigation
import org.ramflux.feature.onboarding.api.BackupRoute
import org.ramflux.feature.onboarding.api.OnboardingRoute
import org.ramflux.feature.permissions.api.PermissionEntry
import org.ramflux.feature.permissions.api.PermissionsRoute

/**
 * Startup places before the shell. The host owns the window insets of the startup screens. With no account open it follows
 * the lock rule: the only account's lock page ([lockPage], given "Add another account") or, with two or more accounts,
 * the account list.
 */
@Composable
fun StartupHost(
    navigate: (NavKey) -> Unit,
    shell: @Composable () -> Unit,
    lockPage: @Composable (onAddAccount: () -> Unit) -> Unit = {},
    model: StartupModel = hiltViewModel(),
    insets: WindowInsets = WindowInsets.safeDrawing
) {
    val ui by model.ui.collectAsStateWithLifecycle()
    // The unlock pages: 0 the entry (MOB-A01), 1 the account's details (A02), 2 the device unlock info (A07).
    var depth by rememberSaveable { mutableIntStateOf(0) }
    LaunchedEffect(ui.place) {
        if (ui.place != StartupPlace.UNLOCK) depth = 0
    }
    Crossfade(targetState = startupView(ui), animationSpec = tween(STARTUP_FADE_MS), label = "startup-view") { view ->
        when (view) {
            // Row 7: the only account's own lock page; its quiet "Add another account" opens the setup choices.
            StartupView.LOCK_PAGE -> StartupSurface(insets) { lockPage { navigate(OnboardingRoute(openAdd = true)) } }
            StartupView.SHELL -> shell()
            // Row 6: no account open and two or more listed: the account list, where each row opens that account's lock page.
            StartupView.ACCOUNT_LIST -> StartupSurface(insets) {
                OnboardingNavigation(
                    onBack = {},
                    onAccountSelected = {},
                    onAccountCreated = { navigate(PermissionsRoute(PermissionEntry.AFTER_ACCOUNT_CREATION, it)) },
                    onRestoreBackup = { navigate(BackupRoute(freshInstall = true)) },
                    handleRootBack = false
                )
            }
            StartupView.PLACE -> {
                val grouped = ui.place == StartupPlace.UNLOCK
                StartupSurface(insets, grouped) {
                    Crossfade(targetState = ui.place, animationSpec = tween(STARTUP_FADE_MS), label = "startup-place") { place ->
                        StartupPlaceScreen(ui.copy(place = place), depth, { depth = it }, navigate, model)
                    }
                }
            }
        }
    }
}

private const val STARTUP_FADE_MS = 220

/** What the startup host draws. */
internal enum class StartupView { LOCK_PAGE, SHELL, ACCOUNT_LIST, PLACE }

/**
 * The lock page is checked first. The start facts and the lock reading are two separate reads; while the lock reading names
 * the only account's lock page, the window cover draws nothing, so a start read that saw an account open (or failed) must
 * never draw the shell uncovered in its place.
 */
internal fun startupView(ui: StartupUi): StartupView = when {
    ui.lockPage -> StartupView.LOCK_PAGE
    ui.place == StartupPlace.SHELL -> StartupView.SHELL
    ui.place == StartupPlace.UNLOCK && ui.accountCount >= 2 -> StartupView.ACCOUNT_LIST
    else -> StartupView.PLACE
}

/** The startup host's side of the screen contract: background behind the system bars and the insets. */
@Composable
internal fun StartupSurface(insets: WindowInsets, grouped: Boolean = false, content: @Composable () -> Unit) {
    val theme = LocalRFTheme.current
    Box(Modifier.fillMaxSize().background(if (grouped) theme.nav else theme.bg).windowInsetsPadding(insets)) { content() }
}

@Composable
private fun StartupPlaceScreen(ui: StartupUi, depth: Int, onDepth: (Int) -> Unit, navigate: (NavKey) -> Unit, model: StartupModel) {
    when (ui.place) {
        StartupPlace.SPLASH, StartupPlace.SHELL -> SplashScreen()
        StartupPlace.GATEWAY -> GatewayScreen(
            onContinue = model::showWelcome,
            onChangeNode = { navigate(OnboardingRoute(openConnection = true)) },
            nodeUrl = ui.nodeUrl
        )
        StartupPlace.WELCOME -> WelcomeScreen(
            onBack = model::showGateway,
            onCreate = { navigate(OnboardingRoute(openCreate = true)) },
            onLink = { navigate(OnboardingRoute(openPair = true)) },
            onRecover = { navigate(OnboardingRoute(openRecover = true)) },
            onRestoreBackup = { navigate(BackupRoute(freshInstall = true)) },
            onDeleteWithRecovery = { navigate(OnboardingRoute(openDeleteWithRecovery = true)) }
        )
        StartupPlace.UNLOCK -> when (depth) {
            0 -> UnlockEntry(
                ui.accountLabel,
                ui.nodeUrl,
                { onDepth(1) },
                { navigate(OnboardingRoute(openConnection = true)) },
                { navigate(OnboardingRoute(openPair = true)) }
            )
            1 -> UnlockDetails(ui.accountLabel, { onDepth(0) }, { onDepth(2) })
            else -> UnlockInfo({ onDepth(1) }, { navigate(OnboardingRoute(unlockId = ui.accountId)) })
        }
    }
}
