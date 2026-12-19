// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.android.push

import android.Manifest
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import dagger.hilt.android.qualifiers.ApplicationContext
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.ramflux.data.AccountAccessRepository
import org.ramflux.data.AccountScopedStore
import org.ramflux.data.AppLockPhase
import org.ramflux.data.ClientPhase
import org.ramflux.data.ClientResult
import org.ramflux.data.ClientSessionRepository
import org.ramflux.data.DeviceDirectoryRepository
import org.ramflux.data.clientDebugEvent
import org.ramflux.push.api.ProviderState
import org.ramflux.push.api.PushProvider
import org.ramflux.push.api.PushToken

/**
 * Maintains one opaque 16-byte unpadded base64url `route_tag` per account in app-private storage,
 * keyed by a SHA-256 digest of the account id so raw account identifiers are never written to prefs.
 */
@Singleton
class RouteTagStore internal constructor(
    private val preferences: SharedPreferences,
    private val random: SecureRandom = SecureRandom()
) : AccountScopedStore {
    @Inject constructor(@ApplicationContext context: Context) : this(
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    )

    private val lock = Any()

    fun getOrCreate(accountId: String): String {
        val key = keyOf(accountId)
        synchronized(lock) {
            preferences.getString(key, null)?.takeIf { it.length in 16..64 }?.let { return it }
            val raw = ByteArray(ROUTE_TAG_BYTES)
            random.nextBytes(raw)
            val tag = Base64.getUrlEncoder().withoutPadding().encodeToString(raw)
            preferences.edit { putString(key, tag) }
            return tag
        }
    }

    /** Resolves an opaque wake [routeTag] back to the matching account among [candidateAccountIds], or null if none matches. */
    fun findAccount(routeTag: String, candidateAccountIds: Collection<String>): String? {
        if (routeTag.isBlank() || candidateAccountIds.isEmpty()) return null
        synchronized(lock) {
            for (accountId in candidateAccountIds) {
                val stored = preferences.getString(keyOf(accountId), null)
                if (stored == routeTag) return accountId
            }
        }
        return null
    }

    override suspend fun purgeAccount(account: String) {
        val key = keyOf(account)
        synchronized(lock) {
            preferences.edit { remove(key) }
        }
    }

    private fun keyOf(accountId: String): String =
        KEY_PREFIX + toHex(MessageDigest.getInstance("sha-256").digest(accountId.toByteArray(Charsets.UTF_8)))

    private companion object {
        const val PREFS_NAME = "push-route-tags"
        const val KEY_PREFIX = "tag."
        const val ROUTE_TAG_BYTES = 16
    }
}

/**
 * Automatically registers this device's FCM push route (`device.push_route.set` with `provider: "fcm"`,
 * `token`, `route_tag`, and `app`) whenever an account unlocks, the app comes to the foreground, or
 * Firebase rotates the registration token. Never logs token values.
 */
@Singleton
class PushRouteCoordinator internal constructor(
    private val appId: String,
    private val session: ClientSessionRepository,
    private val accounts: AccountAccessRepository,
    private val devices: DeviceDirectoryRepository,
    private val provider: PushProvider,
    private val routeTags: RouteTagStore,
    private val scope: CoroutineScope,
    private val notificationsConsented: () -> Boolean = { true }
) {
    @Inject constructor(
        @ApplicationContext context: Context,
        session: ClientSessionRepository,
        accounts: AccountAccessRepository,
        devices: DeviceDirectoryRepository,
        provider: PushProvider,
        routeTags: RouteTagStore
    ) : this(
        appId = context.applicationContext.packageName,
        session = session,
        accounts = accounts,
        devices = devices,
        provider = provider,
        routeTags = routeTags,
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
        notificationsConsented = { isNotificationsConsented(context) }
    )

    private val syncMutex = Mutex()
    private val rotatedToken = MutableStateFlow<PushToken?>(null)
    private val registeredDigests = ConcurrentHashMap<String, String>()
    private var startedJob: Job? = null

    fun start(): Job {
        startedJob?.let { if (it.isActive) return it }
        val job = scope.launch {
            val sessionReady = session.status
                .map {
                    Triple(
                        it.phase == ClientPhase.OPEN && !it.suspended && it.appLock == AppLockPhase.OPEN,
                        it.shownAccount,
                        it.generation
                    )
                }
                .distinctUntilChanged()
            merge(
                sessionReady.map { Unit },
                accounts.revisions.map { Unit },
                provider.state.map { Unit },
                rotatedToken.map { Unit }
            ).collect {
                syncOnce()
            }
        }
        startedJob = job
        return job
    }

    /** Called by [AppWakeSink.onNewToken] when Firebase rotates or issues a new token. Never logs the token. */
    fun onNewToken(token: PushToken) {
        rotatedToken.value = token
        scope.launch { syncOnce() }
    }

    /** Clears cached registration state for [account] (sign-out or removal). */
    fun forgetAccount(account: String) {
        registeredDigests.remove(account)
    }

    /** Registers the current FCM token for all unlocked accounts when session, consent, and provider are ready. */
    suspend fun syncOnce(): Boolean = syncMutex.withLock {
        val status = session.status.value
        if (status.phase != ClientPhase.OPEN || status.suspended || status.appLock != AppLockPhase.OPEN) {
            return@withLock false
        }
        // Never acquire or upload an FCM token before the user grants explicit notification consent.
        if (!notificationsConsented()) {
            clientDebugEvent("push.route.consent_required")
            return@withLock false
        }
        provider.refreshState()
        if (provider.state.value != ProviderState.Ready) return@withLock false
        val catalog = (accounts.list() as? ClientResult.Ready)?.value ?: return@withLock false
        val unlocked = catalog.accounts.filter { it.unlocked }
        if (unlocked.isEmpty()) return@withLock false
        val token = rotatedToken.value ?: provider.token() ?: return@withLock false
        var allSucceeded = true
        for (account in unlocked) {
            val routeTag = routeTags.getOrCreate(account.id)
            val digest = digestPair(token.value, routeTag)
            if (registeredDigests[account.id] == digest) continue
            val result = registerWithRetry(account.id, token.value, routeTag)
            if (result) {
                registeredDigests[account.id] = digest
                clientDebugEvent("push.route.registered")
            } else {
                allSucceeded = false
                clientDebugEvent("push.route.deferred")
            }
        }
        allSucceeded
    }

    private suspend fun registerWithRetry(accountId: String, token: String, routeTag: String): Boolean {
        for (attempt in 0..MAX_RETRIES) {
            val reply = devices.setPushRoute(
                account = accountId,
                provider = PROVIDER_FCM,
                token = token,
                routeTag = routeTag,
                appId = appId
            )
            if (reply is ClientResult.Ready) return true
            if (attempt < MAX_RETRIES) {
                delay(RETRY_DELAY_MS * (attempt + 1))
            }
        }
        return false
    }

    private fun digestPair(token: String, routeTag: String): String =
        toHex(MessageDigest.getInstance("sha-256").digest((token + ":" + routeTag).toByteArray(Charsets.UTF_8)))

    private companion object {
        const val PROVIDER_FCM = "fcm"
        const val MAX_RETRIES = 2
        const val RETRY_DELAY_MS = 1_500L
    }
}

private const val HEX_DIGITS = "0123456789abcdef"

private fun isNotificationsConsented(context: Context): Boolean {
    val app = context.applicationContext
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        val granted = ContextCompat.checkSelfPermission(
            app,
            Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) return false
    }
    return NotificationManagerCompat.from(app).areNotificationsEnabled()
}

private fun toHex(bytes: ByteArray): String {
    val chars = CharArray(bytes.size * 2)
    for (i in bytes.indices) {
        val value = bytes[i].toInt() and 0xFF
        chars[i * 2] = HEX_DIGITS[value ushr 4]
        chars[i * 2 + 1] = HEX_DIGITS[value and 0x0F]
    }
    return String(chars)
}
