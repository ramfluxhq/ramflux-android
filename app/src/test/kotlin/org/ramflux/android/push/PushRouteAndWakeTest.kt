// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.android.push

import android.content.Context
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.test.core.app.ApplicationProvider
import java.util.Base64
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.ramflux.android.SessionLifecycle
import org.ramflux.data.AccountAccessRepository
import org.ramflux.data.AccountCatalog
import org.ramflux.data.AccountSetupAction
import org.ramflux.data.AccountSummary
import org.ramflux.data.ActiveCallGuard
import org.ramflux.data.AppLockPhase
import org.ramflux.data.CallDirection
import org.ramflux.data.CallDirectoryRepository
import org.ramflux.data.CallPhase
import org.ramflux.data.CallRecord
import org.ramflux.data.CallSignal
import org.ramflux.data.CallVideoState
import org.ramflux.data.ClientFeature
import org.ramflux.data.ClientPhase
import org.ramflux.data.ClientResult
import org.ramflux.data.ClientSessionRepository
import org.ramflux.data.ClientSnapshot
import org.ramflux.data.ConversationDirectoryRepository
import org.ramflux.data.ConversationPage
import org.ramflux.data.DeviceDirectoryRepository
import org.ramflux.data.DeviceSummary
import org.ramflux.data.NetworkChangeKind
import org.ramflux.data.NetworkConnectivity
import org.ramflux.feature.calls.CallManager
import org.ramflux.feature.calls.CallStage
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
class PushRouteAndWakeTest {
    @After fun clearGuard() {
        ActiveCallGuard.setActive(false)
    }

    @Test fun pushRouteCoordinatorRegistersFcmRouteWithOpaque16ByteRouteTagAndDeduplicates() = runTest(timeout = 5.seconds) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = context.getSharedPreferences("test-route-tags", Context.MODE_PRIVATE).apply { edit().clear().commit() }
        val routeTags = RouteTagStore(prefs)
        val session = FakePushSession(
            ClientSnapshot(phase = ClientPhase.OPEN, appLock = AppLockPhase.OPEN, shownAccount = "acct-1")
        )
        val accounts = FakePushAccounts(listOf(AccountSummary("acct-1", "Alice", unlocked = true, state = "unlocked")))
        val devices = RecordingPushDevices()
        val provider = FakePushProvider(tokenValue = "tok-initial")

        val coordinator = PushRouteCoordinator(
            appId = "org.ramflux.android",
            session = session,
            accounts = accounts,
            devices = devices,
            provider = provider,
            routeTags = routeTags,
            scope = backgroundScope
        )

        assertTrue(coordinator.syncOnce())
        assertEquals(1, devices.registrations.size)
        val first = devices.registrations.single()
        assertEquals("acct-1", first.account)
        assertEquals("fcm", first.provider)
        assertEquals("tok-initial", first.token)
        assertEquals("org.ramflux.android", first.appId)
        assertEquals("production", first.environment)
        assertEquals("alert", first.capability)
        val decodedTag = Base64.getUrlDecoder().decode(first.routeTag)
        assertEquals("route_tag must decode to 16 bytes", 16, decodedTag.size)

        // Second sync with unchanged token + tag is deduplicated.
        assertTrue(coordinator.syncOnce())
        assertEquals(1, devices.registrations.size)

        // Rotated token registers again with the same account route_tag.
        coordinator.onNewToken(PushToken("tok-rotated"))
        assertTrue(coordinator.syncOnce())
        assertEquals(2, devices.registrations.size)
        assertEquals("tok-rotated", devices.registrations.last().token)
        assertEquals(first.routeTag, devices.registrations.last().routeTag)
    }

    @Test fun pushRouteCoordinatorSkipsFcmRegistrationBeforeNotificationConsent() = runTest(timeout = 5.seconds) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = context.getSharedPreferences("test-route-consent", Context.MODE_PRIVATE).apply { edit().clear().commit() }
        val routeTags = RouteTagStore(prefs)
        val session = FakePushSession(
            ClientSnapshot(phase = ClientPhase.OPEN, appLock = AppLockPhase.OPEN, shownAccount = "acct-1")
        )
        val accounts = FakePushAccounts(listOf(AccountSummary("acct-1", "Alice", unlocked = true, state = "unlocked")))
        val devices = RecordingPushDevices()
        var tokenFetched = false
        val provider = object : PushProvider {
            override val state: StateFlow<ProviderState> = MutableStateFlow(ProviderState.Ready)
            override val channel: DeliveryChannel = DeliveryChannel.FCM
            override fun refreshState() = Unit
            override suspend fun token(): PushToken? {
                tokenFetched = true
                return PushToken("tok-should-not-fetch")
            }
            override suspend fun rotate(): PushToken? = null
            override suspend fun delete() = Unit
        }
        val coordinator = PushRouteCoordinator(
            appId = "org.ramflux.android",
            session = session,
            accounts = accounts,
            devices = devices,
            provider = provider,
            routeTags = routeTags,
            scope = backgroundScope,
            notificationsConsented = { false }
        )

        assertFalse(coordinator.syncOnce())
        assertFalse("provider.token() must not be acquired before notification consent", tokenFetched)
        assertTrue(devices.registrations.isEmpty())
    }

    @Test fun appWakeSinkResolvesRouteTagToMatchingNonActiveUnlockedAccount() = runTest(timeout = 5.seconds) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = context.getSharedPreferences("test-wake-route-match", Context.MODE_PRIVATE).apply { edit().clear().commit() }
        val routeTags = RouteTagStore(prefs)
        val tagA = routeTags.getOrCreate("acct-a")
        val tagB = routeTags.getOrCreate("acct-b")
        assertTrue(tagA != tagB)
        val session = FakePushSession(
            ClientSnapshot(phase = ClientPhase.OPEN, suspended = true, appLock = AppLockPhase.OPEN, shownAccount = "acct-a")
        )
        val accounts = FakePushAccounts(
            listOf(
                AccountSummary("acct-a", "Alice", unlocked = true, state = "unlocked"),
                AccountSummary("acct-b", "Bob", unlocked = true, state = "unlocked")
            )
        )
        val pagedAccounts = mutableListOf<String>()
        val conversations = FakePushConversations(onPageAccount = { pagedAccounts += it })
        val calls = FakePushCalls()
        val callManager = CallManager(calls, RefusingCallMediaEngine(), NoOpCallSystemController)
        val coordinator = PushRouteCoordinator(
            appId = "org.ramflux.android",
            session = session,
            accounts = accounts,
            devices = RecordingPushDevices(),
            provider = FakePushProvider("tok-1"),
            routeTags = routeTags,
            scope = backgroundScope
        )
        val hooks = FakeWakeHooks()
        val sink = AppWakeSink(session, accounts, conversations, calls, callManager, coordinator, null, hooks, routeTags = routeTags)

        sink.onWake(WakeSignal(WakeClass.MESSAGE, tagB, "w-b", highPriority = true, downgraded = false), hooks.now + 5_000L)
        assertTrue(pagedAccounts.isNotEmpty())
        assertTrue("Wake for tagB must drain acct-b instead of active acct-a", pagedAccounts.all { it == "acct-b" })
    }

    @Test fun appWakeSinkHandlesMessageClearAndCallWakesWithBoundedWakeLock() = runTest(timeout = 5.seconds) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = context.getSharedPreferences("test-wake-tags", Context.MODE_PRIVATE).apply { edit().clear().commit() }
        val session = FakePushSession(
            ClientSnapshot(phase = ClientPhase.OPEN, suspended = true, appLock = AppLockPhase.OPEN, shownAccount = "acct-1")
        )
        val accounts = FakePushAccounts(listOf(AccountSummary("acct-1", "Alice", unlocked = true, state = "unlocked")))
        val conversations = FakePushConversations()
        val calls = FakePushCalls()
        val callManager = CallManager(calls, RefusingCallMediaEngine(), NoOpCallSystemController)
        val coordinator = PushRouteCoordinator(
            appId = "org.ramflux.android",
            session = session,
            accounts = accounts,
            devices = RecordingPushDevices(),
            provider = FakePushProvider("tok-1"),
            routeTags = RouteTagStore(prefs),
            scope = backgroundScope
        )
        val hooks = FakeWakeHooks()
        val sink = AppWakeSink(session, accounts, conversations, calls, callManager, coordinator, null, hooks)

        // 1. Message wake: acquires wake lock, wakes core, posts generic notification, re-suspends, releases wake lock.
        sink.onWake(WakeSignal(WakeClass.MESSAGE, "tag-m", "w1", highPriority = true, downgraded = false), hooks.now + 5_000L)
        assertEquals(1, hooks.wakeLocksAcquired)
        assertEquals(1, hooks.wakeLocksReleased)
        assertTrue(hooks.lastWakeLockTimeoutMs <= 15_000L)
        assertEquals(listOf("tag-m"), hooks.postedMessages)
        assertEquals(1, session.foregrounds)
        assertEquals(1, session.backgrounds)

        // 2. Clear wake: cancels notification for the route tag and releases wake lock.
        sink.onWake(WakeSignal(WakeClass.CLEAR, "tag-m", "w2", highPriority = false, downgraded = false), hooks.now + 5_000L)
        assertEquals(listOf("tag-m"), hooks.cancelledMessages)
        assertEquals(2, hooks.wakeLocksAcquired)
        assertEquals(2, hooks.wakeLocksReleased)

        // 3. Call wake with an incoming ringing call: starts foreground call service and populates CallManager.
        calls.records = listOf(
            CallRecord(
                id = "call-42",
                conversation = "conv-1",
                peer = "Bob",
                direction = CallDirection.INCOMING,
                phase = CallPhase.INCOMING_RINGING,
                sequence = 1uL,
                mediaGeneration = 1uL,
                created = 100L,
                answered = null,
                ended = null,
                endReason = null,
                failure = null,
                peerReason = null,
                video = CallVideoState(offered = true)
            )
        )
        sink.onWake(WakeSignal(WakeClass.CALL, "tag-call", "w3", highPriority = true, downgraded = false), hooks.now + 8_000L)
        assertEquals(listOf("tag-call"), hooks.startedCallServices)
        assertEquals(3, hooks.wakeLocksAcquired)
        assertEquals(3, hooks.wakeLocksReleased)
        assertNotNull(callManager.activeCall.value)
        assertEquals("call-42", callManager.activeCall.value!!.callId)
        assertEquals(CallStage.INCOMING, callManager.activeCall.value!!.stage)
        assertTrue(callManager.activeCall.value!!.videoOffered)

        // 4. Call wake when caller already hung up: tears down and clears activeCall.
        callManager.teardown()
        calls.records = emptyList()
        sink.onWake(WakeSignal(WakeClass.CALL, "tag-call-2", "w4", highPriority = true, downgraded = false), hooks.now + 1_000L)
        assertNull(callManager.activeCall.value)
        assertFalse(ActiveCallGuard.isActive)
        assertEquals(4, hooks.wakeLocksReleased)
    }

    @Test
    fun archivedAndHiddenContactsSuppressMessageWakesWhileIncomingOneToOneCallsStillRing() = runTest(timeout = 5.seconds) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = context.getSharedPreferences("test-wake-archived-call", Context.MODE_PRIVATE).apply { edit().clear().commit() }
        val routeTags = RouteTagStore(prefs)
        val tag = routeTags.getOrCreate("acct-1")
        val session = FakePushSession(
            ClientSnapshot(phase = ClientPhase.OPEN, suspended = true, appLock = AppLockPhase.OPEN, shownAccount = "acct-1")
        )
        val accounts = FakePushAccounts(listOf(AccountSummary("acct-1", "Alice", unlocked = true, state = "unlocked")))
        val archivedContactDm = org.ramflux.data.ConversationSummary(
            id = "conv-archived",
            title = "Archived Contact",
            unread = 4uL,
            archived = true,
            isUnread = true,
            unreadMentions = 2L
        )
        val conversations = object : ConversationDirectoryRepository {
            override suspend fun page(account: String, cursor: String?): ClientResult<ConversationPage> =
                ClientResult.Ready(ConversationPage(emptyList(), null))

            override suspend fun archivedPage(account: String, cursor: String?): ClientResult<ConversationPage> =
                ClientResult.Ready(ConversationPage(listOf(archivedContactDm), null))

            override suspend fun searchAvailability(): ClientResult<Unit> = ClientResult.Ready(Unit)
            override suspend fun openAvailability(account: String, conversation: String): ClientResult<Unit> = ClientResult.Ready(Unit)
        }
        val calls = FakePushCalls()
        val callManager = CallManager(calls, RefusingCallMediaEngine(), NoOpCallSystemController)
        val coordinator = PushRouteCoordinator(
            appId = "org.ramflux.android",
            session = session,
            accounts = accounts,
            devices = RecordingPushDevices(),
            provider = FakePushProvider("tok-arch"),
            routeTags = routeTags,
            scope = backgroundScope
        )
        val hooks = FakeWakeHooks()
        val sink = AppWakeSink(session, accounts, conversations, calls, callManager, coordinator, null, hooks, routeTags = routeTags)

        // Negative control: message wake when all unread messages belong to archived conversations posts 0 notifications.
        sink.onWake(WakeSignal(WakeClass.MESSAGE, tag, "wake-arch-msg", highPriority = true, downgraded = false), hooks.now + 5_000L)
        assertTrue("message wake for archived conversation must post 0 notifications", hooks.postedMessages.isEmpty())

        // Positive control (1:1 Private Call Exception): incoming 1:1 voice/video call from archived contact still rings.
        calls.records = listOf(
            CallRecord(
                id = "call-archived-peer",
                conversation = "conv-archived",
                peer = "Archived Contact",
                direction = CallDirection.INCOMING,
                phase = CallPhase.INCOMING_RINGING,
                sequence = 1uL,
                mediaGeneration = 1uL,
                created = 200L,
                answered = null,
                ended = null,
                endReason = null,
                failure = null,
                peerReason = null,
                video = CallVideoState(offered = false)
            )
        )
        sink.onWake(WakeSignal(WakeClass.CALL, tag, "wake-arch-call", highPriority = true, downgraded = false), hooks.now + 8_000L)
        assertEquals(listOf(tag), hooks.startedCallServices)
        assertNotNull("incoming 1:1 call from archived contact must still ring in CallManager", callManager.activeCall.value)
        assertEquals("call-archived-peer", callManager.activeCall.value?.callId)
        assertEquals("conv-archived", callManager.activeCall.value?.conversationId)
        assertEquals(CallStage.INCOMING, callManager.activeCall.value?.stage)

        // Hidden 1:1 contact incoming video call positive control: also rings normally.
        callManager.teardown()
        calls.records = listOf(
            CallRecord(
                id = "call-hidden-peer",
                conversation = "conv-hidden",
                peer = "Hidden Contact",
                direction = CallDirection.INCOMING,
                phase = CallPhase.INCOMING_RINGING,
                sequence = 2uL,
                mediaGeneration = 1uL,
                created = 300L,
                answered = null,
                ended = null,
                endReason = null,
                failure = null,
                peerReason = null,
                video = CallVideoState(offered = true)
            )
        )
        sink.onWake(WakeSignal(WakeClass.CALL, tag, "wake-hidden-call", highPriority = true, downgraded = false), hooks.now + 8_000L)
        assertEquals(2, hooks.startedCallServices.size)
        assertEquals("call-hidden-peer", callManager.activeCall.value?.callId)
        assertEquals(CallStage.INCOMING, callManager.activeCall.value?.stage)
    }

    @Test fun notificationTapRacingWithMessageWakeFinallyNeverBackgroundsForegroundSession() = runTest(timeout = 5.seconds) {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val context = ApplicationProvider.getApplicationContext<Context>()
            val prefs = context.getSharedPreferences("test-wake-race", Context.MODE_PRIVATE).apply { edit().clear().commit() }
            val session = FakePushSession(
                ClientSnapshot(phase = ClientPhase.OPEN, suspended = true, appLock = AppLockPhase.OPEN, shownAccount = "acct-1")
            )
            val accounts = FakePushAccounts(listOf(AccountSummary("acct-1", "Alice", unlocked = true, state = "unlocked")))
            val drainEntered = CompletableDeferred<Unit>()
            val drainRelease = CompletableDeferred<Unit>()
            val conversations = FakePushConversations(onPage = {
                drainEntered.complete(Unit)
                drainRelease.await()
            })
            val calls = FakePushCalls()
            val callManager = CallManager(calls, RefusingCallMediaEngine(), NoOpCallSystemController)
            val coordinator = PushRouteCoordinator(
                appId = "org.ramflux.android",
                session = session,
                accounts = accounts,
                devices = RecordingPushDevices(),
                provider = FakePushProvider("tok-1"),
                routeTags = RouteTagStore(prefs),
                scope = backgroundScope
            )
            val connectivity = object : NetworkConnectivity {
                override fun isOnline(): Boolean = true
                override fun currentNetworkLabel(): String = "wifi"
            }
            var flushes = 0
            val sessionLifecycle = SessionLifecycle(
                session = session,
                connectivity = connectivity,
                onForegroundReady = { flushes++ },
                isProcessForeground = { false }
            )
            val hooks = FakeWakeHooks()
            val sink = AppWakeSink(session, accounts, conversations, calls, callManager, coordinator, null, hooks, sessionLifecycle)

            // Run wake on a worker thread just like FirebaseMessagingService does.
            val wakeDone = CompletableDeferred<Unit>()
            val worker = Thread {
                try {
                    sink.onWake(
                        WakeSignal(WakeClass.MESSAGE, "tag-race", "w-race", highPriority = true, downgraded = false),
                        hooks.now + 2_000L
                    )
                } finally {
                    wakeDone.complete(Unit)
                }
            }
            worker.start()

            // Wait until the wake has foregrounded Core and entered its conversation drain.
            drainEntered.await()
            assertFalse(session.status.value.suspended)

            // User taps the offline notification BEFORE ProcessLifecycleOwner reaches RESUMED (hooks.foreground is still false).
            val owner = DummyOwner()
            sessionLifecycle.onNotificationWakeOpened()
            sessionLifecycle.onStart(owner)
            runCurrent()

            // Release the wake drain so AppWakeSink's finally executes.
            drainRelease.complete(Unit)
            wakeDone.await()
            worker.join(2_000L)
            runCurrent()

            assertEquals("wake finally must NEVER background an active/starting foreground session", 0, session.backgrounds)
            assertFalse("session must remain foregrounded and unsuspended", session.status.value.suspended)
            assertTrue("reconnect hint must be forwarded when online", session.networkChanges.contains(NetworkChangeKind.CHANGED to "wifi"))
            assertTrue("foreground handoff must trigger outbox flush", flushes >= 1)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test fun callWakeRacingWithNotificationTapNeverBackgroundsForegroundSession() = runTest(timeout = 5.seconds) {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val context = ApplicationProvider.getApplicationContext<Context>()
            val prefs = context.getSharedPreferences("test-call-wake-race", Context.MODE_PRIVATE).apply { edit().clear().commit() }
            val session = FakePushSession(
                ClientSnapshot(phase = ClientPhase.OPEN, suspended = true, appLock = AppLockPhase.OPEN, shownAccount = "acct-1")
            )
            val accounts = FakePushAccounts(listOf(AccountSummary("acct-1", "Alice", unlocked = true, state = "unlocked")))
            val pollEntered = CompletableDeferred<Unit>()
            val pollRelease = CompletableDeferred<Unit>()
            val calls = FakePushCalls(onList = {
                pollEntered.complete(Unit)
                pollRelease.await()
            })
            val callManager = CallManager(calls, RefusingCallMediaEngine(), NoOpCallSystemController)
            val coordinator = PushRouteCoordinator(
                appId = "org.ramflux.android",
                session = session,
                accounts = accounts,
                devices = RecordingPushDevices(),
                provider = FakePushProvider("tok-1"),
                routeTags = RouteTagStore(prefs),
                scope = backgroundScope
            )
            val sessionLifecycle = SessionLifecycle(
                session = session,
                connectivity = NetworkConnectivity { true },
                isProcessForeground = { false }
            )
            val hooks = FakeWakeHooks()
            val sink = AppWakeSink(
                session,
                accounts,
                FakePushConversations(),
                calls,
                callManager,
                coordinator,
                null,
                hooks,
                sessionLifecycle
            )

            val wakeDone = CompletableDeferred<Unit>()
            val worker = Thread {
                try {
                    sink.onWake(
                        WakeSignal(WakeClass.CALL, "tag-call-race", "w-call", highPriority = true, downgraded = false),
                        hooks.now + 1_000L
                    )
                } finally {
                    wakeDone.complete(Unit)
                }
            }
            worker.start()

            pollEntered.await()
            sessionLifecycle.onNotificationWakeOpened()
            runCurrent()
            pollRelease.complete(Unit)
            wakeDone.await()
            worker.join(2_000L)
            runCurrent()

            assertEquals("call wake cleanup must not suspend an opened foreground session", 0, session.backgrounds)
            assertFalse(session.status.value.suspended)
        } finally {
            Dispatchers.resetMain()
        }
    }

    private data class RecordedPushRoute(
        val account: String,
        val provider: String,
        val token: String,
        val routeTag: String,
        val appId: String,
        val environment: String,
        val capability: String
    )

    private class RecordingPushDevices : DeviceDirectoryRepository {
        val registrations = mutableListOf<RecordedPushRoute>()

        override suspend fun list(account: String): ClientResult<List<DeviceSummary>> = ClientResult.Ready(emptyList())

        override suspend fun revoke(account: String, device: String): ClientResult<Unit> = ClientResult.Ready(Unit)

        override suspend fun setPushRoute(
            account: String,
            provider: String,
            token: String,
            routeTag: String,
            appId: String,
            environment: String,
            capability: String
        ): ClientResult<Unit> {
            registrations += RecordedPushRoute(account, provider, token, routeTag, appId, environment, capability)
            return ClientResult.Ready(Unit)
        }
    }

    private class FakePushProvider(var tokenValue: String?) : PushProvider {
        override val channel: DeliveryChannel = DeliveryChannel.FCM
        override val state: StateFlow<ProviderState> = MutableStateFlow(ProviderState.Ready)
        override fun refreshState() = Unit
        override suspend fun token(): PushToken? = tokenValue?.let(::PushToken)
        override suspend fun rotate(): PushToken? = token()
        override suspend fun delete() = Unit
    }

    private class FakePushSession(initial: ClientSnapshot) : ClientSessionRepository {
        override val status = MutableStateFlow(initial)
        var foregrounds = 0
        var backgrounds = 0
        val networkChanges = mutableListOf<Pair<NetworkChangeKind, String?>>()

        override suspend fun foreground() {
            foregrounds++
            status.value = status.value.copy(phase = ClientPhase.OPEN, suspended = false)
        }

        override suspend fun background() {
            backgrounds++
            status.value = status.value.copy(suspended = true)
        }

        override suspend fun availability(feature: ClientFeature): ClientResult<Unit> = ClientResult.Ready(Unit)

        override fun notifyNetworkChanged(kind: NetworkChangeKind, label: String?) {
            networkChanges += kind to label
        }
    }

    private class FakePushAccounts(private val rows: List<AccountSummary>) : AccountAccessRepository {
        override val revisions = MutableSharedFlow<Int>(extraBufferCapacity = 4)
        override suspend fun list(): ClientResult<AccountCatalog> = ClientResult.Ready(AccountCatalog(rows, rows.firstOrNull()?.id))

        override suspend fun select(id: String): ClientResult<Unit> = ClientResult.Ready(Unit)
        override suspend fun setup(action: AccountSetupAction): ClientResult<Unit> = ClientResult.Ready(Unit)
        override suspend fun lock(id: String): ClientResult<Unit> = ClientResult.Ready(Unit)
        override suspend fun unlock(id: String, code: CharArray): ClientResult<Unit> = ClientResult.Ready(Unit)
        override suspend fun signOut(id: String): ClientResult<Unit> = ClientResult.Ready(Unit)
        override suspend fun removeLocal(id: String): ClientResult<Unit> = ClientResult.Ready(Unit)
    }

    private class FakePushConversations(
        private val onPage: (suspend () -> Unit)? = null,
        private val onPageAccount: ((String) -> Unit)? = null
    ) : ConversationDirectoryRepository {
        override suspend fun page(account: String, cursor: String?): ClientResult<ConversationPage> {
            onPageAccount?.invoke(account)
            onPage?.invoke()
            return ClientResult.Ready(ConversationPage(emptyList(), null))
        }

        override suspend fun searchAvailability(): ClientResult<Unit> = ClientResult.Ready(Unit)

        override suspend fun openAvailability(account: String, conversation: String): ClientResult<Unit> = ClientResult.Ready(Unit)
    }

    private class FakePushCalls(
        private val onList: (suspend () -> Unit)? = null
    ) : CallDirectoryRepository {
        var records: List<CallRecord> = emptyList()

        override suspend fun list(account: String): ClientResult<List<CallRecord>> {
            onList?.invoke()
            return ClientResult.Ready(records)
        }

        override fun pending(account: String): CallSignal? = null
        override suspend fun signal(account: String, attempt: CallSignal): ClientResult<CallRecord> =
            ClientResult.Ready(attempt.expected.copy(phase = CallPhase.ENDED))

        override suspend fun audioAvailability(): ClientResult<Unit> = ClientResult.Ready(Unit)

        override fun updates(account: String): Flow<ClientResult<Unit>> = emptyFlow()
    }

    private class DummyOwner : LifecycleOwner {
        private val registry = LifecycleRegistry.createUnsafe(this).apply { currentState = Lifecycle.State.STARTED }
        override val lifecycle: Lifecycle get() = registry
    }

    private class FakeWakeHooks : WakePlatformHooks {
        var now = 100_000L
        var foreground = false
        var wakeLocksAcquired = 0
        var wakeLocksReleased = 0
        var lastWakeLockTimeoutMs = 0L
        val postedMessages = mutableListOf<String>()
        val cancelledMessages = mutableListOf<String>()
        val startedCallServices = mutableListOf<String>()

        override fun acquireWakeLock(timeoutMs: Long): AutoCloseable {
            wakeLocksAcquired++
            lastWakeLockTimeoutMs = timeoutMs
            return AutoCloseable { wakeLocksReleased++ }
        }

        override fun isForeground(): Boolean = foreground
        override fun postGenericMessage(routeTag: String) {
            postedMessages += routeTag
        }

        override fun cancelGenericMessage(routeTag: String) {
            cancelledMessages += routeTag
        }

        override fun startIncomingCallService(routeTag: String) {
            startedCallServices += routeTag
        }

        override fun nowMs(): Long = now
    }
}
