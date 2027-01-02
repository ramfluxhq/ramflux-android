// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data

import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import org.ramflux.sdk.*

internal class DefaultAccountAccessRepository(
    private val transport: RepositoryTransport,
    private val stores: AccountScopedStores = AccountScopedStores(),
    /**
     * The account the window presents; an account the user opens (switch, unlock, a new account) becomes it. It tells [stores]
     * when it moves, so it shares them by default.
     */
    private val presented: PresentedAccount = PresentedAccount(stores),
) : AccountAccessRepository {
    private val accounts = DefaultAccountsRepository(transport)
    private val devices = DefaultDevicesRepository(transport)
    private val revisionCount = AtomicInteger()
    private val publishedRevisions = MutableSharedFlow<Int>(replay = 1, extraBufferCapacity = 1)
    override val revisions: Flow<Int> = publishedRevisions

    /**
     * One gate per account id: sign-in, sign-out, removal and lock of one account run one at a time, so the purge and
     * re-admission of one operation never interleave with another's (a second sign-out cannot undo the first).
     */
    private val gates = HashMap<String, Mutex>()

    private suspend fun <T> serial(id: String, body: suspend () -> T): T = synchronized(gates) { gates.getOrPut(id) { Mutex() } }.withLock { body() }
    /** Display names [list] has read in this process, by account id (see [knownLabel]). Memory only, never logged. */
    private val labels = ConcurrentHashMap<String, String>()

    /** Last confirmed unlocked active account summary in memory; cleared on lock, switch, sign-out or removal. */
    @Volatile private var activeAccountCache: AccountSummary? = null

    init {
        stores.onActivity(
            object : AccountActivityListener {
                override suspend fun appLocked(account: String?) {
                    if (account == null || activeAccountCache?.id == account) activeAccountCache = null
                }

                override suspend fun appUnlocked() = Unit

                override suspend fun accountLocked(account: String) {
                    if (activeAccountCache?.id == account) activeAccountCache = null
                }

                override suspend fun switched(active: String?) {
                    if (activeAccountCache?.id != active) activeAccountCache = null
                }
            }
        )
    }

    /**
     * Every account on this device, locked ones included, with its display name (`account.list`). Core strips an app-locked
     * account's row to its id and lock state unless the request names that account, so a locked row without a name this
     * process has read is listed once more with its own id in the header ([lockedName]). A name read before is not
     * copied into the row; callers take it from [knownLabel].
     */
    override suspend fun list(): ClientResult<AccountCatalog> = when (val listed = listed(null)) {
        is CoreResult.Failure -> ClientResult.Failed(listed.error.appProblem())
        is CoreResult.Success -> {
            val rows = listed.value.accounts.map { row ->
                if (row.label != null || labels.containsKey(row.id)) row else row.copy(label = lockedName(row.id))
            }
            remember(rows)
            val summaries = rows.map {
                AccountSummary(
                    id = it.id,
                    label = it.label,
                    unlocked = it.state == "unlocked",
                    state = it.state,
                    localDeviceIsPrimary = it.localDeviceIsPrimary,
                    canDeleteAccount = it.canDeleteAccount,
                    accountDeleteMode = AccountDeleteMode.fromWire(it.accountDeleteMode),
                    accountDeleteUnavailableReason = it.accountDeleteUnavailableReason,
                )
            }
            activeAccountCache = summaries.firstOrNull { it.id == listed.value.activeAccountId && it.unlocked }
            ClientResult.Ready(AccountCatalog(summaries, listed.value.activeAccountId))
        }
    }

    private suspend fun listed(header: String?): CoreResult<AccountListMetadata> =
        when (val result = accounts.accountList(RepositoryContext(header), JsonObject(emptyMap()))) {
            is CoreResult.Failure -> result
            is CoreResult.Success -> AccountListMetadataReader.read(result.value)
        }

    /** The name core keeps on the app-locked row of [id] when the request header names that account; null when none. */
    private suspend fun lockedName(id: String): String? =
        (listed(id) as? CoreResult.Success)?.value?.accounts?.firstOrNull { it.id == id }?.label

    override fun knownLabel(id: String): String? = labels[id]

    override fun cachedActiveAccount(): AccountSummary? = activeAccountCache

    /** Removal notices waiting for the app window; a burst keeps the newest few. Memory only, never logged. */
    private val removals = Channel<String?>(REMOVAL_NOTICES, BufferOverflow.DROP_OLDEST)
    override val removedNotices: Flow<String?> = removals.receiveAsFlow()

    override fun announceRemoved(name: String?) {
        removals.trySend(name)
    }

    /** Called after `account.session.changed` reports `deleted`, `remote_deleted`, or `unlinked`. */
    internal suspend fun onSessionTerminated(id: String) {
        labels.remove(id)
        if (activeAccountCache?.id == id) activeAccountCache = null
        publishedRevisions.emit(revisionCount.incrementAndGet())
    }

    /** A row with a name renews it; a row without one (an app-locked account) keeps it; an account no longer listed drops it. */
    private fun remember(rows: List<AccountListEntry>) {
        rows.forEach { row -> row.label?.let { labels[row.id] = it } }
        labels.keys.retainAll(rows.mapTo(HashSet()) { it.id })
    }
    override suspend fun select(id: String): ClientResult<Unit> = serial(id) {
        // Authoritative state is checked for every selection, not trusted from a previous screen, and under the account's
        // gate, so a sign-out that completes between the check and the switch cannot be undone by the switch.
        val catalog = when (val current = list()) {
            is ClientResult.Ready -> current.value
            is ClientResult.Failed -> return@serial current
            is ClientResult.Unavailable -> return@serial current
        }
        if (catalog.accounts.none { it.id == id && it.unlocked }) return@serial unavailable()
        switch(id)
    }
    override suspend fun unlock(id: String, code: CharArray): ClientResult<Unit> {
        if (!acceptable(id) || !AccountCode.complete(code)) {
            code.fill('\u0000')
            return if (acceptable(id)) codeRefused() else invalid()
        }
        return serial(id) {
            // The SDK field keeps its historical name; its value is the six-digit account code.
            val unlocked = accounts.accountUnlock(
                RepositoryContext(id, UUID.randomUUID().toString()),
                SecretBody.fields { chars("passphrase", code) }
            )
            when (unlocked) {
                is CoreResult.Failure -> ClientResult.Failed(unlocked.appProblem())
                is CoreResult.Success -> {
                    unlocked.value.close()
                    switch(id)
                }
            }
        }
    }
    override suspend fun signOut(id: String): ClientResult<Unit> {
        if (!acceptable(id)) return invalid()
        return leave(id) { accounts.accountSign_out(RepositoryContext(id, UUID.randomUUID().toString()), SecretBody.fields {}) }
    }
    override suspend fun removeLocal(id: String): ClientResult<Unit> {
        if (!acceptable(id)) return invalid()
        return leave(id) {
            // The SDK requires the account id itself as the typed confirmation.
            val body = SecretBody.fields { publicText("confirmation", id) }
            accounts.accountRemove_local(RepositoryContext(id, UUID.randomUUID().toString()), body)
        }.also { if (it is ClientResult.Ready) labels.remove(id) }
    }

    override suspend fun deleteCapability(id: String): ClientResult<AccountDeleteCapability> {
        if (!acceptable(id)) return invalid()
        return when (val status = accounts.accountStatus(RepositoryContext(id), JsonObject(emptyMap()))) {
            is CoreResult.Failure -> ClientResult.Failed(status.error.appProblem())
            is CoreResult.Success -> when (val cap = AccountListMetadataReader.deleteCapability(status.value)) {
                is CoreResult.Failure -> ClientResult.Failed(cap.error.appProblem())
                is CoreResult.Success -> ClientResult.Ready(
                    AccountDeleteCapability(
                        localDeviceIsPrimary = cap.value.localDeviceIsPrimary,
                        canDeleteAccount = cap.value.canDeleteAccount,
                        mode = AccountDeleteMode.fromWire(cap.value.accountDeleteMode),
                        unavailableReason = cap.value.accountDeleteUnavailableReason,
                    )
                )
            }
        }
    }

    override suspend fun deleteAccount(
        id: String,
        authMode: AccountDeleteAuthMode,
        answer: suspend () -> CharArray?,
    ): ClientResult<Unit> {
        if (!acceptable(id)) return invalid()
        return serial(id) {
            withContext(NonCancellable) {
                // End any active call first; NEVER purge stores, push routes, or biometrics before SDK returns Ok!
                ActiveCallGuard.endActiveCall()
                val body = SecretBody.fields {
                    publicText("confirmation", id)
                    publicText("auth_mode", authMode.wire)
                    publicFlag("release_username", true)
                    publicFlag("retire_owned_agents", true)
                }
                val context = RepositoryContext(
                    accountId = id,
                    operationId = UUID.randomUUID().toString(),
                    deadlineUnixMs = System.currentTimeMillis() + DELETE_DEADLINE_MS,
                )
                val reply = try {
                    transport.withAttendedCredential(id, { _ -> answer() }) {
                        accounts.accountDelete(context, body)
                    }
                } catch (_: AttendedCodeBusyException) {
                    body.close()
                    return@withContext ClientResult.Failed(
                        ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.NONE, statusName = AccountCodeRefusal.APP_LOCK_CHANGE_BUSY.name.lowercase())
                    )
                }
                when (reply) {
                    is CoreResult.Failure -> ClientResult.Failed(reply.appProblem())
                    is CoreResult.Success -> {
                        reply.value.close()
                        labels.remove(id)
                        if (activeAccountCache?.id == id) activeAccountCache = null
                        stores.purgeBeforeClose(id)
                        publishedRevisions.emit(revisionCount.incrementAndGet())
                        ClientResult.Ready(Unit)
                    }
                }
            }
        }
    }

    override suspend fun deleteAccountWithRecovery(homeNodeId: String, phrase: CharArray): ClientResult<Unit> {
        val trimmedNode = homeNodeId.trim()
        val phraseCopy = phrase.copyOf()
        try {
            if (trimmedNode.isEmpty() || trimmedNode.length > 253 || phraseCopy.isEmpty()) return invalid()
            val body = SecretBody.fields {
                publicText("home_node_id", trimmedNode)
                publicFlag("release_username", true)
                publicFlag("retire_owned_agents", true)
            }
            val context = RepositoryContext(
                accountId = null,
                operationId = UUID.randomUUID().toString(),
                deadlineUnixMs = System.currentTimeMillis() + DELETE_DEADLINE_MS,
            )
            val reply = try {
                transport.withAttendedCredential(null, { _ -> phraseCopy.copyOf() }) {
                    accounts.accountDelete_with_recovery(context, body)
                }
            } catch (_: AttendedCodeBusyException) {
                body.close()
                return ClientResult.Failed(
                    ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.NONE, statusName = AccountCodeRefusal.APP_LOCK_CHANGE_BUSY.name.lowercase())
                )
            }
            return when (reply) {
                is CoreResult.Failure -> ClientResult.Failed(reply.appProblem())
                is CoreResult.Success -> {
                    reply.value.close()
                    publishedRevisions.emit(revisionCount.incrementAndGet())
                    ClientResult.Ready(Unit)
                }
            }
        } finally {
            phrase.fill('\u0000')
            phraseCopy.fill('\u0000')
        }
    }

    override suspend fun unlinkSelf(id: String, allowOfflineForceLocal: Boolean): ClientResult<Unit> {
        if (!acceptable(id)) return invalid()
        return serial(id) {
            withContext(NonCancellable) {
                // End any active call first; NEVER purge stores, push routes, or biometrics before SDK returns Ok!
                ActiveCallGuard.endActiveCall()
                val body = SecretBody.fields {
                    publicText("confirmation", id)
                    publicFlag("allow_offline_force_local", allowOfflineForceLocal)
                }
                val context = RepositoryContext(
                    accountId = id,
                    operationId = UUID.randomUUID().toString(),
                    deadlineUnixMs = System.currentTimeMillis() + UNLINK_DEADLINE_MS,
                )
                when (val reply = devices.unlink_self(context, body)) {
                    is CoreResult.Failure -> ClientResult.Failed(reply.appProblem())
                    is CoreResult.Success -> {
                        reply.value.close()
                        labels.remove(id)
                        if (activeAccountCache?.id == id) activeAccountCache = null
                        stores.purgeBeforeClose(id)
                        publishedRevisions.emit(revisionCount.incrementAndGet())
                        ClientResult.Ready(Unit)
                    }
                }
            }
        }
    }

    /**
     * Sign-out or removal: purge the account's host stores (which shuts its cards), then [close] it in the core. Once the
     * purge starts the whole body runs without cancellation, so a caller that goes away cannot leave the account open in
     * the core with its cards shut. Any body that still did not complete (an unexpected exception) re-admits the account
     * when the core says it is still open.
     */
    private suspend fun leave(id: String, close: suspend () -> CoreResult<SecretReply>): ClientResult<Unit> = serial(id) {
        withContext(NonCancellable) {
            var settled = false
            try {
                val result = if (!stores.purgeBeforeClose(id)) {
                    readmitIfOpen(id)
                    storageFailed()
                } else {
                    closed(id, close())
                }
                settled = true
                result
            } finally {
                if (!settled) readmitIfOpen(id)
            }
        }
    }

    /**
     * A sign-out or removal that did not complete re-admits the account only when the core confirms it is still listed and
     * unlocked. A failure because the account had already left (a second sign-out, a removal of a signed-out account) or
     * an unreadable list keeps it closed; the next deliberate sign-in admits it again.
     */
    private suspend fun readmitIfOpen(id: String) {
        val listed = try {
            list()
        } catch (_: Exception) {
            return
        }
        val catalog = (listed as? ClientResult.Ready)?.value ?: return
        if (catalog.accounts.any { it.id == id && it.unlocked }) stores.admit(id)
    }
    private suspend fun closed(id: String, result: CoreResult<SecretReply>): ClientResult<Unit> = when (result) {
        is CoreResult.Failure -> {
            // The account may still be open on this device; only then may its cards open again.
            readmitIfOpen(id)
            ClientResult.Failed(result.appProblem())
        }
        is CoreResult.Success -> {
            result.value.close()
            if (activeAccountCache?.id == id) activeAccountCache = null
            publishedRevisions.emit(revisionCount.incrementAndGet())
            ClientResult.Ready(Unit)
        }
    }
    private suspend fun switch(id: String): ClientResult<Unit> =
        when (val result = accounts.accountSwitch(RepositoryContext(id, UUID.randomUUID().toString()), SecretBody.fields {})) {
            is CoreResult.Failure -> ClientResult.Failed(result.error.appProblem())
            is CoreResult.Success -> {
                result.value.close()
                // The account left behind is no longer shown: what it held on screen is cleared before the new one is admitted.
                presented.switchTo(id)
                stores.admit(id)
                publishedRevisions.emit(revisionCount.incrementAndGet())
                ClientResult.Ready(Unit)
            }
        }
    override suspend fun lock(id: String): ClientResult<Unit> {
        if (!acceptable(id)) return invalid()
        return serial(id) {
            // Media work of the account stops before the SDK drains it, so nothing resumes or reads while it locks.
            stores.seal(id)
            when (val locked = accounts.accountLock(RepositoryContext(id, UUID.randomUUID().toString()), SecretBody.fields {})) {
                is CoreResult.Failure -> {
                    readmitIfOpen(id)
                    ClientResult.Failed(locked.appProblem())
                }
                is CoreResult.Success -> {
                    locked.value.close()
                    if (activeAccountCache?.id == id) activeAccountCache = null
                    stores.accountLocked(id)
                    publishedRevisions.emit(revisionCount.incrementAndGet())
                    ClientResult.Ready(Unit)
                }
            }
        }
    }
    override suspend fun networkingLive(id: String): ClientResult<Boolean> {
        if (!acceptable(id)) return invalid()
        return when (val status = accounts.accountStatus(RepositoryContext(id), JsonObject(emptyMap()))) {
            is CoreResult.Failure -> ClientResult.Failed(status.error.appProblem())
            is CoreResult.Success -> when (val networking = AccountListMetadataReader.networking(status.value)) {
                is CoreResult.Failure -> ClientResult.Failed(networking.error.appProblem())
                is CoreResult.Success -> ClientResult.Ready(networking.value == "live")
            }
        }
    }
    override suspend fun localDeviceAuthorized(id: String): ClientResult<Boolean?> {
        if (!acceptable(id)) return invalid()
        return when (val status = accounts.accountStatus(RepositoryContext(id), JsonObject(emptyMap()))) {
            is CoreResult.Failure -> ClientResult.Failed(status.error.appProblem())
            is CoreResult.Success -> when (val authorized = AccountListMetadataReader.localDeviceAuthorized(status.value)) {
                is CoreResult.Failure -> ClientResult.Failed(authorized.error.appProblem())
                is CoreResult.Success -> ClientResult.Ready(authorized.value)
            }
        }
    }
    override suspend fun networkingRecoveryNeeded(id: String): ClientResult<Boolean> {
        if (!acceptable(id)) return invalid()
        return when (val status = accounts.accountStatus(RepositoryContext(id), JsonObject(emptyMap()))) {
            is CoreResult.Failure -> ClientResult.Failed(status.error.appProblem())
            is CoreResult.Success -> when (val needed = AccountListMetadataReader.networkingRecoveryNeeded(status.value)) {
                is CoreResult.Failure -> ClientResult.Failed(needed.error.appProblem())
                is CoreResult.Success -> ClientResult.Ready(needed.value)
            }
        }
    }
    private fun codeRefused() = ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.NONE, statusName = "not_six_digits"))
    private fun storageFailed() = ClientResult.Failed(ClientProblem(ClientFailureKind.STORAGE, 8, ClientOutcome.NONE))
    private fun acceptable(id: String) = id.isNotEmpty() && id.length <= 128
    private fun invalid() = ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.NONE))
    override suspend fun setup(action: AccountSetupAction): ClientResult<Unit> = unavailable()
    private fun unavailable() = ClientResult.Unavailable(ClientFeature.ONBOARDING, UnavailableReason.CUSTODY_PROVIDER_REQUIRED)
}

private const val REMOVAL_NOTICES = 4
private const val DELETE_DEADLINE_MS = 120_000L
private const val UNLINK_DEADLINE_MS = 60_000L
