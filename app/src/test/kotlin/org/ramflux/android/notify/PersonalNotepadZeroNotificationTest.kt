// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.android.notify

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.ramflux.android.push.AppWakeSink
import org.ramflux.android.push.PushRouteCoordinator
import org.ramflux.android.push.RouteTagStore
import org.ramflux.android.push.WakePlatformHooks
import org.ramflux.android.shell.ShellBadges
import org.ramflux.android.shell.computeShellBadges
import org.ramflux.data.AccountAccessRepository
import org.ramflux.data.AccountCatalog
import org.ramflux.data.AccountSetupAction
import org.ramflux.data.AccountSummary
import org.ramflux.data.AppLockPhase
import org.ramflux.data.CallDirection
import org.ramflux.data.CallDirectoryRepository
import org.ramflux.data.CallPhase
import org.ramflux.data.CallRecord
import org.ramflux.data.CallSignal
import org.ramflux.data.ClientFeature
import org.ramflux.data.ClientPhase
import org.ramflux.data.ClientResult
import org.ramflux.data.ClientSessionRepository
import org.ramflux.data.ClientSnapshot
import org.ramflux.data.ConversationChange
import org.ramflux.data.ConversationDirectoryRepository
import org.ramflux.data.ConversationHeader
import org.ramflux.data.ConversationPage
import org.ramflux.data.ConversationSummary
import org.ramflux.data.DeviceDirectoryRepository
import org.ramflux.data.DeviceSummary
import org.ramflux.data.MessageHistoryRepository
import org.ramflux.data.MessageSummary
import org.ramflux.data.SendReceipt
import org.ramflux.feature.calls.CallManager
import org.ramflux.feature.calls.NoOpCallSystemController
import org.ramflux.feature.calls.RefusingCallMediaEngine
import org.ramflux.push.api.DeliveryChannel
import org.ramflux.push.api.ProviderState
import org.ramflux.push.api.PushProvider
import org.ramflux.push.api.PushToken
import org.ramflux.push.api.WakeClass
import org.ramflux.push.api.WakeSignal
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PersonalNotepadZeroNotificationTest {
    private val notepadId = "notepad:AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"

    @Test
    fun notepadProducesZeroShellBadgesZeroOsNotificationsZeroInAppBannersAndZeroWakeAlerts() =
        runTest(StandardTestDispatcher(), timeout = 5.seconds) {
            val notepadForgedUnread = ConversationSummary(
                id = notepadId,
                title = "",
                unread = 9uL,
                archived = false,
                isUnread = true,
                isNotepad = true,
                notificationSuppressed = true
            )
            val suppressedRow = ConversationSummary(
                id = "dm-suppressed",
                title = "Silent",
                unread = 4uL,
                archived = false,
                isUnread = true,
                notificationSuppressed = true
            )
            val realDm = ConversationSummary(
                id = "dm-real",
                title = "Alice",
                unread = 2uL,
                archived = false,
                isUnread = true
            )

            // 1. Shell tab badges ignore Notepad and notificationSuppressed rows even if forged unread > 0, while counting real DM.
            assertEquals(
                ShellBadges(messages = 2uL, groups = 0uL),
                computeShellBadges(listOf(notepadForgedUnread, suppressedRow, realDm), mlsGroups = null)
            )

            // 2. MessageNotificationDriver + InAppBanners emit ZERO OS notifications and ZERO foreground banners on Notepad activity.
            val session = object : ClientSessionRepository {
                override val status = MutableStateFlow(
                    ClientSnapshot(ClientPhase.OPEN, generation = 1, appLock = AppLockPhase.OPEN, shownAccount = "a")
                )
                override suspend fun foreground() = Unit
                override suspend fun background() = Unit
                override suspend fun availability(feature: ClientFeature) = ClientResult.Ready(Unit)
            }
            val accounts = object : AccountAccessRepository {
                override val revisions = MutableSharedFlow<Int>(extraBufferCapacity = 4)
                override suspend fun list() = ClientResult.Ready(
                    AccountCatalog(listOf(AccountSummary("a", "Work", true, "unlocked")), "a")
                )
                override suspend fun select(id: String) = ClientResult.Ready(Unit)
                override suspend fun setup(action: AccountSetupAction) = ClientResult.Ready(Unit)
            }
            var dirRows = listOf(
                notepadForgedUnread.copy(unread = 0uL, isUnread = false),
                realDm.copy(unread = 0uL, isUnread = false)
            )
            val dirEvents = MutableSharedFlow<ClientResult<ConversationChange>>(extraBufferCapacity = 8)
            val directory = object : ConversationDirectoryRepository {
                override suspend fun page(account: String, cursor: String?) = ClientResult.Ready(ConversationPage(dirRows, null))
                override suspend fun searchAvailability() = ClientResult.Ready(Unit)
                override suspend fun openAvailability(account: String, conversation: String) = ClientResult.Ready(Unit)
                override fun changes(account: String) = dirEvents
            }
            val postedTokens = mutableListOf<String>()
            val notifier = object : MessageNotifier {
                override fun allowed() = true
                override fun post(token: String) {
                    postedTokens += token
                }
            }
            val routes = NotificationRoutes(accounts)
            val history = object : MessageHistoryRepository {
                override suspend fun read(account: String, conversation: String) = ClientResult.Ready(
                    listOf(MessageSummary("m1", "peer", own = false, deleted = false, text = "Hello"))
                )
                override suspend fun header(account: String, conversation: String) = ClientResult.Ready(ConversationHeader("Alice"))
                override suspend fun sendAvailability() = ClientResult.Ready(Unit)
                override suspend fun send(account: String, conversation: String, text: String, operationId: String) =
                    ClientResult.Ready(SendReceipt("m2"))
            }
            val banners = InAppBanners(history, routes, session)
            var observedBanner: InAppBanner? = null
            val bannerJob = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                banners.current.collect { observedBanner = it }
            }
            val driverJob = MessageNotificationDriver(session, accounts, directory, notifier, routes, banners) { false }
                .start(backgroundScope)
            runCurrent()

            // Notepad unread growth in background -> ZERO OS notifications!
            dirRows = listOf(notepadForgedUnread, realDm.copy(unread = 0uL, isUnread = false))
            dirEvents.emit(ClientResult.Ready(ConversationChange.Reload))
            runCurrent()
            assertTrue("Notepad activity must never post an OS notification", postedTokens.isEmpty())

            // Notepad announce in foreground -> ZERO in-app banners!
            banners.announce("a", notepadForgedUnread)
            banners.announce("a", suppressedRow)
            runCurrent()
            assertNull("Notepad and suppressed rows must never display an in-app banner", observedBanner)

            // Positive control: genuine 1:1 DM activity DOES notify and announce banner.
            banners.announce("a", realDm)
            runCurrent()
            assertEquals("dm-real", observedBanner?.conversation)

            // 3. AppWakeSink background push wake when only Notepad has activity -> ZERO wake notifications AND ZERO incoming calls!
            val context = ApplicationProvider.getApplicationContext<Context>()
            val prefs = context.getSharedPreferences("test-notepad-wake", Context.MODE_PRIVATE).apply { edit().clear().commit() }
            val routeTags = RouteTagStore(prefs)
            val tag = routeTags.getOrCreate("a")
            val suspendedSession = object : ClientSessionRepository {
                override val status = MutableStateFlow(
                    ClientSnapshot(ClientPhase.OPEN, suspended = true, appLock = AppLockPhase.OPEN, shownAccount = "a")
                )
                override suspend fun foreground() {
                    status.value = status.value.copy(suspended = false)
                }
                override suspend fun background() {
                    status.value = status.value.copy(suspended = true)
                }
                override suspend fun availability(feature: ClientFeature) = ClientResult.Ready(Unit)
            }
            val notepadOnlyDirectory = object : ConversationDirectoryRepository {
                override suspend fun page(account: String, cursor: String?) =
                    ClientResult.Ready(ConversationPage(listOf(notepadForgedUnread), null))
                override suspend fun searchAvailability() = ClientResult.Ready(Unit)
                override suspend fun openAvailability(account: String, conversation: String) = ClientResult.Ready(Unit)
            }
            val calls = object : CallDirectoryRepository {
                override suspend fun list(account: String): ClientResult<List<CallRecord>> = ClientResult.Ready(
                    listOf(
                        CallRecord(
                            id = "forged-notepad-call",
                            conversation = notepadId,
                            peer = notepadId,
                            direction = CallDirection.INCOMING,
                            phase = CallPhase.INCOMING_RINGING,
                            sequence = 1uL,
                            mediaGeneration = 1uL,
                            created = 100L,
                            answered = null,
                            ended = null,
                            endReason = null,
                            failure = null,
                            peerReason = null
                        )
                    )
                )
                override fun pending(account: String): CallSignal? = null
                override suspend fun signal(account: String, attempt: CallSignal): ClientResult<CallRecord> =
                    ClientResult.Ready(attempt.expected)
                override suspend fun audioAvailability(): ClientResult<Unit> = ClientResult.Ready(Unit)
                override fun updates(account: String): Flow<ClientResult<Unit>> = emptyFlow()
            }
            val callManager = CallManager(calls, RefusingCallMediaEngine(), NoOpCallSystemController)
            val devices = object : DeviceDirectoryRepository {
                override suspend fun list(account: String): ClientResult<List<DeviceSummary>> = ClientResult.Ready(emptyList())
                override suspend fun revoke(account: String, device: String): ClientResult<Unit> = ClientResult.Ready(Unit)
            }
            val provider = object : PushProvider {
                override val channel: DeliveryChannel = DeliveryChannel.FCM
                override val state: StateFlow<ProviderState> = MutableStateFlow(ProviderState.Ready)
                override fun refreshState() = Unit
                override suspend fun token(): PushToken? = PushToken("tok-1")
                override suspend fun rotate(): PushToken? = token()
                override suspend fun delete() = Unit
            }
            val coordinator = PushRouteCoordinator(
                "org.ramflux.android",
                suspendedSession,
                accounts,
                devices,
                provider,
                routeTags,
                backgroundScope
            )
            val postedWakes = mutableListOf<String>()
            val startedCallServices = mutableListOf<String>()
            val hooks = object : WakePlatformHooks {
                override fun acquireWakeLock(timeoutMs: Long): AutoCloseable = AutoCloseable {}
                override fun isForeground(): Boolean = false
                override fun postGenericMessage(routeTag: String) {
                    postedWakes += routeTag
                }
                override fun cancelGenericMessage(routeTag: String) = Unit
                override fun startIncomingCallService(routeTag: String) {
                    startedCallServices += routeTag
                }
                override fun nowMs(): Long = 10_000L
            }
            val sink = AppWakeSink(
                suspendedSession,
                accounts,
                notepadOnlyDirectory,
                calls,
                callManager,
                coordinator,
                null,
                hooks,
                routeTags = routeTags
            )
            sink.onWake(WakeSignal(WakeClass.MESSAGE, tag, "w-note-msg", highPriority = true, downgraded = false), 11_000L)
            assertTrue("Notepad-only wake must post 0 background notifications", postedWakes.isEmpty())

            sink.onWake(WakeSignal(WakeClass.CALL, tag, "w-note-call", highPriority = true, downgraded = false), 11_000L)
            assertNull("Forged Notepad incoming call must never populate CallManager", callManager.activeCall.value)
            assertTrue(!org.ramflux.data.ActiveCallGuard.isActive)

            bannerJob.cancel()
            driverJob.cancel()
        }
}
