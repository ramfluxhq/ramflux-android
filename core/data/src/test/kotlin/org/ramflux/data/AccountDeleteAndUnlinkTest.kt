// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.ramflux.sdk.CoreClient
import org.ramflux.sdk.CoreResult
import org.ramflux.sdk.FakeAbi
import org.ramflux.sdk.SecretReply
import org.ramflux.sdk.SecretRequest
import org.ramflux.sdk.SessionChangedEvent

class AccountDeleteAndUnlinkTest {
    @Test
    fun deleteAccountPurgesStoresStrictlyAfterSdkOk() = runTest {
        val timeline = mutableListOf<String>()
        val abi = FakeAbi().apply {
            completionBody = buildJsonObject { put("deleted", JsonPrimitive(true)) }
        }
        val client = (CoreClient.open(abi, "/test/delete-ok", "a".repeat(64)) as CoreResult.Success).value
        try {
            val base = SdkRepositoryTransport { client }
            var lastDeadlineMs = 0L
            val transport = object : RepositoryTransport by base {
                override suspend fun executeSecret(request: SecretRequest): CoreResult<SecretReply> {
                    timeline += "sdk:${request.method}"
                    lastDeadlineMs = request.deadlineUnixMs
                    return base.executeSecret(request)
                }
            }
            val stores = AccountScopedStores().apply {
                register { account -> timeline += "purge:$account" }
            }
            val repo = DefaultAccountAccessRepository(transport, stores)

            val result = repo.deleteAccount("acc-1", AccountDeleteAuthMode.REAUTH) { "246813".toCharArray() }
            assertTrue(result is ClientResult.Ready)
            assertEquals(listOf("sdk:account.delete", "purge:acc-1"), timeline)
            assertTrue(lastDeadlineMs > System.currentTimeMillis() + 60_000L)
        } finally {
            client.close()
        }
    }

    @Test
    fun deleteAccountNeverPurgesStoresOnSdkFailure() = runTest {
        val timeline = mutableListOf<String>()
        val abi = FakeAbi().apply {
            completionCode = 12
        }
        val client = (CoreClient.open(abi, "/test/delete-fail", "a".repeat(64)) as CoreResult.Success).value
        try {
            val base = SdkRepositoryTransport { client }
            val transport = object : RepositoryTransport by base {
                override suspend fun executeSecret(request: SecretRequest): CoreResult<SecretReply> {
                    timeline += "sdk:${request.method}:fail"
                    return base.executeSecret(request)
                }
            }
            val stores = AccountScopedStores().apply {
                register { account -> timeline += "purge:$account" }
            }
            val repo = DefaultAccountAccessRepository(transport, stores)

            val result = repo.deleteAccount("acc-1", AccountDeleteAuthMode.REAUTH) { "246813".toCharArray() }
            assertTrue(result is ClientResult.Failed)
            assertEquals(listOf("sdk:account.delete:fail"), timeline)
        } finally {
            client.close()
        }
    }

    @Test
    fun unlinkSelfPurgesStoresStrictlyAfterSdkOk() = runTest {
        val timeline = mutableListOf<String>()
        val abi = FakeAbi().apply {
            completionBody = buildJsonObject { put("unlinked", JsonPrimitive(true)) }
        }
        val client = (CoreClient.open(abi, "/test/unlink-ok", "a".repeat(64)) as CoreResult.Success).value
        try {
            val base = SdkRepositoryTransport { client }
            val transport = object : RepositoryTransport by base {
                override suspend fun executeSecret(request: SecretRequest): CoreResult<SecretReply> {
                    timeline += "sdk:${request.method}"
                    return base.executeSecret(request)
                }
            }
            val stores = AccountScopedStores().apply {
                register { account -> timeline += "purge:$account" }
            }
            val repo = DefaultAccountAccessRepository(transport, stores)

            val result = repo.unlinkSelf("acc-2")
            assertTrue(result is ClientResult.Ready)
            assertEquals(listOf("sdk:device.unlink_self", "purge:acc-2"), timeline)
        } finally {
            client.close()
        }
    }

    @Test
    fun deleteAccountWithRecoveryUsesNullAccountIdAndWipesPhrase() = runTest {
        val abi = FakeAbi().apply {
            completionBody = buildJsonObject { put("deleted", JsonPrimitive(true)) }
        }
        val client = (CoreClient.open(abi, "/test/delete-recovery", "a".repeat(64)) as CoreResult.Success).value
        try {
            val base = SdkRepositoryTransport { client }
            var observedRequestAccount: String? = "UNSET"
            var observedCredentialAccount: String? = "UNSET"
            val transport = object : RepositoryTransport by base {
                override suspend fun executeSecret(request: SecretRequest): CoreResult<SecretReply> {
                    observedRequestAccount = request.accountId
                    return base.executeSecret(request)
                }
                override suspend fun <T> withAttendedCredential(
                    account: String?,
                    answer: suspend (Int) -> CharArray?,
                    body: suspend () -> T,
                ): T {
                    observedCredentialAccount = account
                    return base.withAttendedCredential(account, answer, body)
                }
            }
            val repo = DefaultAccountAccessRepository(transport, AccountScopedStores())
            val phrase = "alpha beta gamma".toCharArray()

            val result = repo.deleteAccountWithRecovery("node-1", phrase)
            assertTrue(result is ClientResult.Ready)
            assertNull(observedRequestAccount)
            assertNull(observedCredentialAccount)
            assertTrue(phrase.all { it == '\u0000' })
        } finally {
            client.close()
        }
    }

    @Test
    fun sessionRepositoryPurgesAndEmitsNoticeOnRemoteDeleted() = runTest {
        var sessionListener: ((SessionChangedEvent) -> Unit)? = null
        val driver = object : ClientLifecycleDriver {
            override suspend fun open(): ClientResult<Unit> = ClientResult.Ready(Unit)
            override suspend fun suspend(): ClientResult<Unit> = ClientResult.Ready(Unit)
            override suspend fun appLockRead(): AppLockReading = AppLockReading(AppLockPhase.OPEN, enabled = false, account = null)
            override fun onSessionChanged(listener: (SessionChangedEvent) -> Unit) {
                sessionListener = listener
            }
        }
        val purged = mutableListOf<String>()
        val stores = AccountScopedStores().apply { register { purged += it } }
        val repo = DefaultClientSessionRepository(driver, io = Dispatchers.Unconfined, stores = stores)
        repo.foreground()

        val noticeFlow = MutableSharedFlow<AccountSessionNotice>(replay = 1)
        val job = backgroundScope.launch {
            noticeFlow.emit(repo.sessionNotices.first())
        }
        sessionListener?.invoke(SessionChangedEvent("acc-9", "remote_deleted", "account_deleted"))
        job.join()

        val notice = noticeFlow.first()
        assertEquals("acc-9", notice.accountId)
        assertEquals(AccountSessionTerminationKind.REMOTE_DELETED, notice.kind)
        assertEquals(listOf("acc-9"), purged)
    }
}
