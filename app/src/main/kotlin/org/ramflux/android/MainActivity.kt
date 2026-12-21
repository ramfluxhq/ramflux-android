// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.android

import android.content.Intent
import android.graphics.Color as AndroidColor
import android.os.Build
import android.os.Bundle
import android.view.Window
import android.view.WindowManager
import android.view.contentcapture.ContentCaptureManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.exclude
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.statusBars
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.core.view.WindowCompat
import androidx.fragment.app.FragmentActivity
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation3.runtime.NavKey
import androidx.navigation3.runtime.rememberNavBackStack
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import org.ramflux.android.notify.AndroidMessageNotifier
import org.ramflux.android.notify.InAppBanners
import org.ramflux.android.notify.NotificationOpener
import org.ramflux.android.notify.NotificationRoutes
import org.ramflux.android.notify.installInAppBannerHost
import org.ramflux.android.shell.RamfluxShell
import org.ramflux.android.shell.SHELL_ROUTE_POLICY
import org.ramflux.android.shell.SHELL_TAB_ROOTS
import org.ramflux.android.shell.ShellBadgeModel
import org.ramflux.android.shell.StartupHost
import org.ramflux.android.shell.StartupModel
import org.ramflux.android.shell.StartupView
import org.ramflux.android.shell.startupView
import org.ramflux.data.AppLockPhase
import org.ramflux.data.Appearance
import org.ramflux.data.AppearanceRepository
import org.ramflux.data.CallDirection
import org.ramflux.data.CallDirectoryRepository
import org.ramflux.data.CallPhase
import org.ramflux.data.ClientPhase
import org.ramflux.data.ClientResult
import org.ramflux.data.ClientSessionRepository
import org.ramflux.data.ClientSnapshot
import org.ramflux.data.LanguageRepository
import org.ramflux.data.MlsGroupDeepLink
import org.ramflux.data.MlsGroupSession
import org.ramflux.data.appLockCovers
import org.ramflux.data.appLockGuarded
import org.ramflux.designsystem.AppLanguageProvider
import org.ramflux.designsystem.AppLockCoverFocus
import org.ramflux.designsystem.AppLockCoverReader
import org.ramflux.designsystem.AppLockCoverState
import org.ramflux.designsystem.AppLockFocusGuard
import org.ramflux.designsystem.LocalAppLockCoverFocus
import org.ramflux.designsystem.LocalAppLockCoverReader
import org.ramflux.designsystem.LocalAppLockCovered
import org.ramflux.designsystem.LocalSecureWindows
import org.ramflux.designsystem.ThemeCatalog
import org.ramflux.designsystem.focusBlockedWhileCovered
import org.ramflux.designsystem.hiddenWhileCovered
import org.ramflux.designsystem.kit.LocalAccountDialogSecure
import org.ramflux.feature.appshell.AppShellNavigation
import org.ramflux.feature.appshell.ShellPage
import org.ramflux.feature.appshell.api.ShellHome
import org.ramflux.feature.calls.ActiveCallSnapshot
import org.ramflux.feature.calls.CallForegroundService
import org.ramflux.feature.calls.CallManager
import org.ramflux.feature.calls.CallNotificationBus
import org.ramflux.feature.calls.CallNotificationCommand
import org.ramflux.feature.calls.CallReturnBar
import org.ramflux.feature.calls.CallSessionNavigation
import org.ramflux.feature.calls.api.CallRoute
import org.ramflux.feature.chat.api.ChatRoute
import org.ramflux.feature.onboarding.AppLockCover
import org.ramflux.feature.onboarding.AppLockViewModel
import org.ramflux.feature.onboarding.BackupNavigation
import org.ramflux.feature.onboarding.OnboardingNavigation
import org.ramflux.feature.onboarding.api.BackupRoute
import org.ramflux.feature.onboarding.api.OnboardingRoute
import org.ramflux.feature.permissions.PermissionsNavigation
import org.ramflux.feature.permissions.api.PermissionEntry
import org.ramflux.feature.permissions.api.PermissionsRoute
import org.ramflux.feature.settings.LocalAppLockReauthSecure
import org.ramflux.navigation.rememberTopLevelNavigator
import org.ramflux.push.api.DeliveryRoute
import org.ramflux.push.ui.DeliveryNavigation
import org.ramflux.push.ui.DeliverySheetHost
import org.ramflux.push.ui.rememberPermissionFlowFinished

@AndroidEntryPoint
class MainActivity : FragmentActivity() {
    @Inject lateinit var language: LanguageRepository

    @Inject lateinit var notificationRoutes: NotificationRoutes

    @Inject lateinit var banners: InAppBanners

    @Inject lateinit var appearance: AppearanceRepository

    @Inject lateinit var session: ClientSessionRepository

    @Inject lateinit var sessionLifecycle: SessionLifecycle

    @Inject lateinit var mlsGroups: MlsGroupSession

    @Inject lateinit var calls: CallDirectoryRepository

    @Inject lateinit var callManager: CallManager

    /** Incoming `ramflux://group/join?l=...` deep link held in memory only until the active account unlocks; never logged. */
    private val pendingGroupLink = MutableStateFlow<String?>(null)

    private data class PendingCallIntent(val accountId: String, val callId: String, val answer: Boolean, val video: Boolean = false)

    /** Incoming call notification tap held in memory until the shell is unlocked. */
    private val pendingCallIntent = MutableStateFlow<PendingCallIntent?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        applySecureCapturePolicy(window, BuildConfig.DEBUG)
        applyRecentsAndCapturePolicy(this)
        if (savedInstanceState == null) {
            openNotification(intent)
            captureGroupDeepLink(intent)
            captureCallIntent(intent)
        }
        setContent {
            val look by appearance.appearance.collectAsStateWithLifecycle()
            val systemDark = isSystemInDarkTheme()
            val isDark = ThemeCatalog.find(look.themeId)?.dark ?: when (look.value) {
                Appearance.LIGHT -> false
                Appearance.DARK -> true
                Appearance.SYSTEM -> systemDark
            }
            SideEffect {
                val barStyle = if (isDark) {
                    SystemBarStyle.dark(AndroidColor.TRANSPARENT)
                } else {
                    SystemBarStyle.light(AndroidColor.TRANSPARENT, AndroidColor.TRANSPARENT)
                }
                enableEdgeToEdge(statusBarStyle = barStyle, navigationBarStyle = barStyle)
            }
            val locale by language.language.collectAsStateWithLifecycle()
            AppLanguageProvider(locale.value.tag) {
                // Debuggable builds expose the Compose test tags as view ids so the opt-in real-run suite
                // (UiAutomator, across processes) can find stable handles. Nothing else changes.
                TestTagsAsIds(BuildConfig.DEBUG) {
                    // The app-lock cover is up while the lock is on or unread: windows hide, and FLAG_SECURE hides the recents preview.
                    val status by session.status.collectAsStateWithLifecycle()
                    val covered = status.appLockCovers()
                    LaunchedEffect(covered) { applyCoverCapturePolicy(window, BuildConfig.DEBUG, covered) }
                    val startup: StartupModel = hiltViewModel()
                    val startupUi by startup.ui.collectAsStateWithLifecycle()
                    // The tab stacks live here, above the startup gate, so a locked session can drop
                    // account routes from them before the shell is shown again.
                    val tabs = rememberTopLevelNavigator(SHELL_TAB_ROOTS)
                    val rootStack = rememberNavBackStack(ShellHome)
                    // The banner is not shown for the conversation the user is looking at.
                    LaunchedEffect(tabs) {
                        snapshotFlow { tabs.current.lastOrNull() as? ChatRoute }.collect {
                            banners.chatOpened(it?.accountId, it?.conversationId)
                        }
                    }
                    // Consume any incoming `ramflux://group/join?l=...` deep link once an account is active and unlocked.
                    val incomingLink by pendingGroupLink.collectAsStateWithLifecycle()
                    LaunchedEffect(incomingLink, startupUi.activeAccount, covered) {
                        val link = incomingLink
                        val account = startupUi.activeAccount
                        if (link != null && account != null && !covered) {
                            pendingGroupLink.value = null
                            mlsGroups.submitJoin(account, link)
                            tabs.select(1)
                        }
                    }
                    DisposableEffect(Unit) { onDispose { banners.chatOpened(null, null) } }
                    val coverFocus = remember { AppLockCoverFocus() }
                    // One lock model for the window's cover and for the only account's lock page at the root.
                    val lock: AppLockViewModel = hiltViewModel()
                    // Picker results and taps in library windows read the cover from the session itself: on the return
                    // from the background they can arrive before this composition has seen the cover rise.
                    val coverReader = remember(session) {
                        AppLockCoverReader({ session.status.value.coverState() }, session.status.map { it.coverState() })
                    }
                    // The realrun build shows the account-code sheet unsecured so UI automation can read it; never shipped.
                    // Shell windows refuse capture in release builds; debug builds let them follow this window.
                    CompositionLocalProvider(
                        LocalAppLockCovered provides covered,
                        LocalAppLockCoverFocus provides coverFocus,
                        LocalAppLockCoverReader provides coverReader,
                        LocalSecureWindows provides !BuildConfig.DEBUG,
                        LocalAppLockReauthSecure provides !BuildConfig.REALRUN,
                        LocalAccountDialogSecure provides !BuildConfig.REALRUN
                    ) {
                        Box(Modifier.fillMaxSize()) {
                            AppLockFocusGuard(covered)
                            // The shell under the cover is hidden from accessibility services and UI automation.
                            Box(Modifier.fillMaxSize().hiddenWhileCovered(covered).focusBlockedWhileCovered(covered)) {
                                AppShellNavigation(
                                    // Ready only while the host draws the shell: under the lock page, account-scoped root pages are dropped too.
                                    shellReady = startupView(startupUi) == StartupView.SHELL,
                                    policy = SHELL_ROUTE_POLICY,
                                    tabs = tabs,
                                    sessionAccount = startupUi.activeAccount,
                                    rootStack = rootStack,
                                    home = { navigate ->
                                        StartupHost(navigate, shell = {
                                            // Shown only for an unlocked session: a tapped notification waits here behind the unlock.
                                            NotificationOpener(notificationRoutes, tabs)
                                            val pendingCall by pendingCallIntent.collectAsStateWithLifecycle()
                                            LaunchedEffect(pendingCall, startupUi.activeAccount, covered) {
                                                val target = pendingCall ?: return@LaunchedEffect
                                                val activeAccount = startupUi.activeAccount ?: return@LaunchedEffect
                                                if (covered || target.accountId != activeAccount) return@LaunchedEffect
                                                pendingCallIntent.value = null
                                                val alreadyOnRoot = rootStack.any { (it as? CallRoute)?.callId == target.callId }
                                                val alreadyOnTab = (tabs.current.lastOrNull() as? CallRoute)?.callId == target.callId
                                                if (!alreadyOnRoot && !alreadyOnTab) {
                                                    navigate(CallRoute(target.accountId, callId = target.callId))
                                                }
                                                if (target.answer) {
                                                    val command = if (target.video) {
                                                        CallNotificationCommand.ANSWER_VIDEO
                                                    } else {
                                                        CallNotificationCommand.ANSWER
                                                    }
                                                    CallNotificationBus.emit(
                                                        target.accountId,
                                                        target.callId,
                                                        command
                                                    )
                                                }
                                            }
                                            // Present incoming ringing 1:1 calls automatically regardless of active tab.
                                            val activeAccount = startupUi.activeAccount
                                            val presentedCallIds = remember { mutableSetOf<String>() }
                                            LaunchedEffect(activeAccount, covered) {
                                                if (activeAccount == null || covered) return@LaunchedEffect
                                                suspend fun presentRinging() {
                                                    val list = (calls.list(activeAccount) as? ClientResult.Ready)?.value ?: return
                                                    val activeIds = list.mapTo(mutableSetOf()) { it.id }
                                                    presentedCallIds.retainAll(activeIds)
                                                    val ringing = list.firstOrNull {
                                                        it.direction == CallDirection.INCOMING &&
                                                            it.phase == CallPhase.INCOMING_RINGING &&
                                                            it.id !in presentedCallIds
                                                    } ?: return
                                                    presentedCallIds.add(ringing.id)
                                                    val openOnRoot = rootStack.any { (it as? CallRoute)?.callId == ringing.id }
                                                    val openOnTab = (tabs.current.lastOrNull() as? CallRoute)?.callId == ringing.id
                                                    if (!openOnRoot && !openOnTab) {
                                                        navigate(CallRoute(activeAccount, callId = ringing.id))
                                                    }
                                                }
                                                presentRinging()
                                                calls.updates(activeAccount).collect { presentRinging() }
                                            }
                                            val shellBadges: ShellBadgeModel = hiltViewModel()
                                            val badges by shellBadges.badges.collectAsStateWithLifecycle()
                                            val activeCall by callManager.activeCall.collectAsStateWithLifecycle()
                                            var pendingJoinLink by remember { mutableStateOf<String?>(null) }
                                            Column(Modifier.fillMaxSize()) {
                                                val liveCall = activeCall
                                                val onCallScreen = liveCall != null && (
                                                    rootStack.any { it.matchesLiveCall(liveCall) } ||
                                                        tabs.current.lastOrNull()?.matchesLiveCall(liveCall) == true
                                                    )
                                                val showReturnToCallBar = liveCall != null && !onCallScreen && liveCall.showReturnBar
                                                if (showReturnToCallBar && liveCall != null) {
                                                    SideEffect {
                                                        WindowCompat.getInsetsController(window, window.decorView)
                                                            .isAppearanceLightStatusBars = false
                                                    }
                                                    DisposableEffect(isDark) {
                                                        onDispose {
                                                            WindowCompat.getInsetsController(window, window.decorView)
                                                                .isAppearanceLightStatusBars = !isDark
                                                        }
                                                    }
                                                    CallReturnBar(
                                                        peer = liveCall.peer,
                                                        stage = liveCall.stage,
                                                        answeredAtMonotonicMs = liveCall.answeredAtMonotonicMs,
                                                        muted = liveCall.muted,
                                                        onOpenCall = { navigate(CallRoute(liveCall.accountId, callId = liveCall.callId)) },
                                                        onToggleMute = callManager::toggleMute,
                                                        onEndCall = callManager::hangUpActive
                                                    )
                                                }
                                                val shellInsets = if (showReturnToCallBar) {
                                                    WindowInsets.safeDrawing.exclude(WindowInsets.statusBars)
                                                } else {
                                                    WindowInsets.safeDrawing
                                                }
                                                Box(Modifier.weight(1f).fillMaxWidth()) {
                                                    RamfluxShell(
                                                        tabs,
                                                        SHELL_ROUTE_POLICY,
                                                        navigate,
                                                        insets = shellInsets,
                                                        badges = badges,
                                                        onJoinGroupLink = { _, link ->
                                                            pendingJoinLink = link
                                                            tabs.select(1)
                                                        },
                                                        pendingJoinLink = pendingJoinLink,
                                                        onConsumeJoinLink = { pendingJoinLink = null }
                                                    )
                                                }
                                            }
                                            DeliverySheetHost(onSetUp = { navigate(DeliveryRoute) })
                                        }, lockPage = { add -> AppLockCover(lock, asPage = true, onAddAccount = add) })
                                    }
                                ) { onBack, navigate ->
                                    // Root-stack pages: ShellPage applies the window insets and the width cap the screens no longer own.
                                    entry<PermissionsRoute> { route ->
                                        val finished = rememberPermissionFlowFinished()
                                        ShellPage {
                                            PermissionsNavigation(route, {
                                                startup.refreshNow()
                                                finished()
                                                onBack()
                                            }, modifier = it)
                                        }
                                    }
                                    entry<CallRoute> { route ->
                                        SideEffect {
                                            WindowCompat.getInsetsController(window, window.decorView).apply {
                                                isAppearanceLightStatusBars = false
                                                isAppearanceLightNavigationBars = false
                                            }
                                        }
                                        DisposableEffect(isDark) {
                                            onDispose {
                                                WindowCompat.getInsetsController(window, window.decorView).apply {
                                                    isAppearanceLightStatusBars = !isDark
                                                    isAppearanceLightNavigationBars = !isDark
                                                }
                                            }
                                        }
                                        CallSessionNavigation(
                                            route.accountId,
                                            route.conversationId,
                                            route.callId,
                                            onClose = onBack,
                                            onMicrophonePermission = { navigate(PermissionsRoute(PermissionEntry.MICROPHONE)) },
                                            modifier = Modifier.fillMaxSize(),
                                            video = route.video,
                                            onCameraPermission = { navigate(PermissionsRoute(PermissionEntry.CAMERA_PHOTO)) }
                                        )
                                    }
                                    entry<DeliveryRoute> { ShellPage { DeliveryNavigation(onBack, modifier = it) } }
                                    entry<BackupRoute> { route ->
                                        ShellPage {
                                            // A restored account opens with its new code, or starts phrase recovery of its networking.
                                            BackupNavigation(
                                                route.freshInstall,
                                                onBack,
                                                modifier = it,
                                                onUnlock = { account ->
                                                    onBack()
                                                    navigate(OnboardingRoute(unlockId = account))
                                                },
                                                onRecover = { account ->
                                                    onBack()
                                                    navigate(OnboardingRoute(recoverId = account))
                                                }
                                            )
                                        }
                                    }
                                    entry<OnboardingRoute> { route ->
                                        ShellPage {
                                            OnboardingNavigation(
                                                onBack = onBack,
                                                onAccountSelected = {
                                                    startup.refreshNow()
                                                    onBack()
                                                },
                                                // The finished ceremony leaves the stack, so back from the permission step goes into the account.
                                                onAccountCreated = {
                                                    startup.refreshNow()
                                                    onBack()
                                                    navigate(PermissionsRoute(PermissionEntry.AFTER_ACCOUNT_CREATION, it))
                                                },
                                                onRestoreBackup = { navigate(BackupRoute(freshInstall = true)) },
                                                openCreate = route.openCreate,
                                                unlockId = route.unlockId,
                                                recoverId = route.recoverId,
                                                openAdd = route.openAdd,
                                                openConnection = route.openConnection,
                                                openPair = route.openPair,
                                                openRecover = route.openRecover,
                                                openDeleteWithRecovery = route.openDeleteWithRecovery,
                                                modifier = it
                                            )
                                        }
                                    }
                                }
                            }
                            // The app-lock cover draws above every shell page; it keeps the shell state underneath.
                            AppLockCover(lock, accountCount = startupUi.accountCount)
                        }
                    }
                }
            }
        }
        // The banner's own view, added after the content so it draws above every screen of this window.
        installInAppBannerHost(this, banners, language, appearance)
    }

    /**
     * The recents preview is taken as the activity leaves the foreground, so capture is refused here, synchronously,
     * whenever the lock is on or unread. The composition's cover policy clears the flag again in debug builds.
     */
    override fun onPause() {
        if (session.status.value.appLockGuarded()) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        super.onPause()
    }

    override fun onStop() {
        if (session.status.value.appLockGuarded()) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        super.onStop()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        openNotification(intent)
        captureGroupDeepLink(intent)
        captureCallIntent(intent)
    }

    /** Captures a tapped incoming/ongoing call notification intent without logging account or call ids. */
    private fun captureCallIntent(intent: Intent?) {
        val accountId = intent?.getStringExtra(CallForegroundService.EXTRA_ACCOUNT)?.takeIf { it.isNotBlank() } ?: return
        val callId = intent.getStringExtra(CallForegroundService.EXTRA_CALL_ID)?.takeIf { it.isNotBlank() } ?: return
        val action = intent.getStringExtra(CallForegroundService.EXTRA_CALL_ACTION)
        val video = action == CallForegroundService.ACTION_ANSWER_VIDEO
        val answer = action == CallForegroundService.ACTION_ANSWER || video
        pendingCallIntent.value = PendingCallIntent(accountId, callId, answer, video)
        intent.removeExtra(CallForegroundService.EXTRA_ACCOUNT)
        intent.removeExtra(CallForegroundService.EXTRA_CALL_ID)
        intent.removeExtra(CallForegroundService.EXTRA_CALL_ACTION)
    }

    /** Captures a `ramflux://group/join?l=...` deep link verbatim without parsing `l` or logging it. */
    private fun captureGroupDeepLink(intent: Intent?) {
        val link = MlsGroupDeepLink.extract(intent?.dataString) ?: return
        pendingGroupLink.value = link
        intent?.data = null
    }

    /** A tapped message or offline wake notification: claims foreground ownership and routes in memory. */
    private fun openNotification(intent: Intent?) {
        val token = intent?.getStringExtra(AndroidMessageNotifier.EXTRA_TOKEN)
        val fromWake = intent?.getBooleanExtra(AndroidMessageNotifier.EXTRA_WAKE, false) == true
        if (token != null || fromWake) {
            sessionLifecycle.onNotificationWakeOpened()
        }
        notificationRoutes.open(token)
        intent?.removeExtra(AndroidMessageNotifier.EXTRA_TOKEN)
        intent?.removeExtra(AndroidMessageNotifier.EXTRA_WAKE)
    }
}

/** True when [this] route is showing the active [liveCall] (by call id or initial outgoing conversation). */
private fun NavKey.matchesLiveCall(liveCall: ActiveCallSnapshot): Boolean {
    val route = this as? CallRoute ?: return false
    if (route.accountId != liveCall.accountId) return false
    return route.callId == liveCall.callId ||
        (route.callId == null && route.conversationId != null && route.conversationId == liveCall.conversationId) ||
        (route.callId == null && route.conversationId == null)
}

/** The cover as [appLockCovers] decides it, split into an unread lock state (held results wait) and a locked one. */
internal fun ClientSnapshot.coverState(): AppLockCoverState = when {
    !appLockCovers() -> AppLockCoverState.DOWN
    phase == ClientPhase.OPEN && appLock == AppLockPhase.UNKNOWN -> AppLockCoverState.UNREAD
    else -> AppLockCoverState.LOCKED
}

/**
 * While the app-lock cover is up, every build refuses capture of the window (the recents preview included). Release
 * builds stay secure at all times, as [applySecureCapturePolicy] sets them; debug builds clear the flag once the
 * cover is down, so they stay capturable as before.
 */
internal fun applyCoverCapturePolicy(window: Window, debugBuild: Boolean, covered: Boolean) {
    if (!debugBuild || covered) {
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
    } else {
        window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
    }
}

/** Release windows reject capture. Debug windows stay capturable. */
internal fun applySecureCapturePolicy(window: Window, debugBuild: Boolean) {
    if (!debugBuild) {
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
    }
}

/**
 * Every build, before any content: the Overview thumbnail is a blank theme card (API 33+) and content capture
 * services get no session for this activity, so neither can keep what a screen or the in-app banner shows.
 */
internal fun applyRecentsAndCapturePolicy(activity: ComponentActivity) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        activity.setRecentsScreenshotEnabled(false)
    }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        activity.getSystemService(ContentCaptureManager::class.java)?.setContentCaptureEnabled(false)
    }
}

@androidx.compose.runtime.Composable
private fun TestTagsAsIds(enabled: Boolean, content: @androidx.compose.runtime.Composable () -> Unit) {
    if (!enabled) {
        content()
        return
    }
    val probe = if (RealRunProbe.enabled) RealRunProbe else null
    androidx.compose.runtime.CompositionLocalProvider(org.ramflux.designsystem.kit.LocalSecretWordsProbe provides probe) {
        androidx.compose.foundation.layout.Box(
            androidx.compose.ui.Modifier.semantics { testTagsAsResourceId = true },
            propagateMinConstraints = true
        ) { content() }
    }
}
