// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.chat

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.ramflux.data.ClientResult
import org.ramflux.data.InMemoryMlsGroupNotices
import org.ramflux.data.MlsGroup
import org.ramflux.data.MlsGroupCatchUp
import org.ramflux.data.MlsGroupHistory
import org.ramflux.data.MlsGroupMember
import org.ramflux.data.MlsGroupPage
import org.ramflux.data.MlsGroupPostState
import org.ramflux.data.MlsGroupPush
import org.ramflux.data.MlsGroupQuota
import org.ramflux.data.MlsGroupRepository
import org.ramflux.data.MlsGroupRole
import org.ramflux.data.MlsGroupSend
import org.ramflux.data.MlsGroupSession
import org.ramflux.data.UnavailableMlsGroups
import org.ramflux.designsystem.RamfluxTheme
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MlsGroupChatNoQuotaTest {
    @get:Rule val compose = createComposeRule()

    private class LegacyQuotaMlsRepo(
        private val nowMs: Long,
        private val sendState: MlsGroupPostState = MlsGroupPostState.Sent(2L)
    ) : MlsGroupRepository by UnavailableMlsGroups {
        override suspend fun info(account: String, groupId: String): ClientResult<MlsGroup> = ClientResult.Ready(
            MlsGroup(
                groupId = groupId,
                name = "Design",
                members = 5L,
                agents = 0L,
                approval = false,
                myRole = MlsGroupRole.OWNER,
                hostNode = null,
                hostIpVisible = false,
                push = MlsGroupPush.ALL,
                catchUp = MlsGroupCatchUp.IDLE,
                catchUpDone = 0L,
                catchUpTotal = 0L,
                privacyDelayArmed = true,
                privacySendAfter = nowMs + 120_000L,
                quotaPost = MlsGroupQuota(limit = 20L, remaining = 1L, firstDay = true, resetsAt = nowMs + 3_600_000L),
                quotaCommit = MlsGroupQuota(limit = 16L, remaining = 2L, firstDay = true, resetsAt = nowMs + 3_600_000L),
                lastLogSeq = 1L,
                lastActivityAt = nowMs,
                unread = 0L,
                unreadMentions = 0L,
                readLogSeq = 1L,
                lastPost = null
            )
        )

        override suspend fun history(
            account: String,
            groupId: String,
            afterLogSeq: Long?,
            beforeLogSeq: Long?,
            limit: Int
        ): ClientResult<MlsGroupHistory> = ClientResult.Ready(
            MlsGroupHistory(posts = emptyList(), floorLogSeq = 1L, lastLogSeq = 1L, more = false)
        )

        override suspend fun members(account: String, groupId: String, cursor: String?): ClientResult<MlsGroupPage<MlsGroupMember>> =
            ClientResult.Ready(
                MlsGroupPage(
                    items = listOf(MlsGroupMember("me", "Me", MlsGroupRole.OWNER, aiFlag = false, devices = 1L, isMe = true)),
                    cursor = null
                )
            )

        override suspend fun send(
            account: String,
            groupId: String,
            text: String,
            replyTo: String?,
            mentions: List<String>
        ): ClientResult<MlsGroupSend> = ClientResult.Ready(MlsGroupSend("post-rl", sendState))
    }

    @Test
    fun groupChatNeverShowsPostOrFirstDayQuotaLineEvenWhenLegacyQuotaFieldsArePresent() {
        val nowMs = 1_700_000_000_000L
        Dispatchers.setMain(UnconfinedTestDispatcher())
        val sessionScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            val session = MlsGroupSession(LegacyQuotaMlsRepo(nowMs), sessionScope, clock = { nowMs })
            val vm = MlsGroupChatViewModel(session, InMemoryMlsGroupNotices(), clock = { nowMs })
            vm.onAction(ChatAction.Load("acct-1", "g-1", "Design"))

            val loaded = runBlocking {
                withTimeout(3_000) {
                    vm.state.first { it.loaded && it.mls?.privacyEta != null }
                }
            }
            assertNotNull(loaded.mls?.privacyEta)

            compose.setContent {
                RamfluxTheme {
                    ChatScreen(state = loaded, onAction = {})
                }
            }
            // Positive control: privacy-delay ETA line still renders above the composer.
            compose.onNodeWithTag("mls-privacy-eta").assertExists()
            // Mandate check: post/first-day quota bar never renders even when legacy quota fields are present.
            compose.onNodeWithTag("mls-quota-line").assertDoesNotExist()
        } finally {
            sessionScope.cancel()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun legacyFirstDayRateLimitedSendUsesNeutralTemporaryBusyWording() {
        val nowMs = 1_700_000_000_000L
        Dispatchers.setMain(UnconfinedTestDispatcher())
        val sessionScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            val rateLimited = MlsGroupPostState.RateLimited(
                MlsGroupQuota(limit = 20L, remaining = 0L, firstDay = true, resetsAt = null)
            )
            val session = MlsGroupSession(LegacyQuotaMlsRepo(nowMs, rateLimited), sessionScope, clock = { nowMs })
            val vm = MlsGroupChatViewModel(session, InMemoryMlsGroupNotices(), clock = { nowMs })
            vm.onAction(ChatAction.Load("acct-1", "g-1", "Design"))
            runBlocking {
                withTimeout(3_000) { vm.state.first { it.loaded } }
            }
            vm.onAction(ChatAction.Draft("hello"))
            vm.onAction(ChatAction.Send)

            val failedState = runBlocking {
                withTimeout(3_000) {
                    vm.state.first { state ->
                        state.rows.filterIsInstance<MessageItem>()
                            .any { it.groupDelivery?.kind == GroupDeliveryKind.NOT_SENT }
                    }
                }
            }
            val delivery = failedState.rows.filterIsInstance<MessageItem>()
                .first { it.groupDelivery?.kind == GroupDeliveryKind.NOT_SENT }
                .groupDelivery
            assertEquals(GroupReason.RATE_LIMITED_NO_RESET, delivery?.reason)

            compose.setContent {
                RamfluxTheme {
                    ChatScreen(state = failedState, onAction = {})
                }
            }
            val text = compose.onNodeWithTag("mls-send-state")
                .fetchSemanticsNode()
                .config
                .getOrNull(SemanticsProperties.Text)
                ?.joinToString("") { it.text }
                .orEmpty()
            assertTrue("Expected temporary busy wording, got: $text", text.contains("Temporarily busy"))
            assertFalse("Must never mention daily limit: $text", text.contains("Daily limit", ignoreCase = true))
            assertFalse("Must never mention first day: $text", text.contains("first day", ignoreCase = true))
            compose.onNodeWithTag("mls-quota-line").assertDoesNotExist()
        } finally {
            sessionScope.cancel()
            Dispatchers.resetMain()
        }
    }
}
