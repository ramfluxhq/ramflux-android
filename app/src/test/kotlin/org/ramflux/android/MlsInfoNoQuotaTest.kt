// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.android

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollTo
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.ramflux.data.ClientResult
import org.ramflux.data.MlsFailure
import org.ramflux.data.MlsGroup
import org.ramflux.data.MlsGroupCatchUp
import org.ramflux.data.MlsGroupPush
import org.ramflux.data.MlsGroupQuota
import org.ramflux.data.MlsGroupRepository
import org.ramflux.data.MlsGroupRole
import org.ramflux.data.MlsGroupSession
import org.ramflux.data.UnavailableMlsGroups
import org.ramflux.designsystem.RamfluxTheme
import org.ramflux.feature.mlsgroups.MlsInfoAction
import org.ramflux.feature.mlsgroups.MlsInfoScreen
import org.ramflux.feature.mlsgroups.MlsInfoViewModel
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MlsInfoNoQuotaTest {
    @get:Rule val compose = createComposeRule()

    private class LegacyQuotaInfoRepo : MlsGroupRepository by UnavailableMlsGroups {
        override suspend fun info(account: String, groupId: String): ClientResult<MlsGroup> = ClientResult.Ready(
            MlsGroup(
                groupId = groupId,
                name = "Core Team",
                members = 5L,
                agents = 1L,
                approval = true,
                myRole = MlsGroupRole.OWNER,
                hostNode = null,
                hostIpVisible = false,
                push = MlsGroupPush.ALL,
                catchUp = MlsGroupCatchUp.IDLE,
                catchUpDone = 0L,
                catchUpTotal = 0L,
                privacyDelayArmed = true,
                privacySendAfter = null,
                quotaPost = MlsGroupQuota(limit = 20L, remaining = 1L, firstDay = true, resetsAt = 1_700_003_600_000L),
                quotaCommit = MlsGroupQuota(limit = 16L, remaining = 2L, firstDay = true, resetsAt = 1_700_003_600_000L),
                lastLogSeq = 3L,
                lastActivityAt = null,
                unread = 0L,
                unreadMentions = 0L,
                readLogSeq = 3L,
                lastPost = null
            )
        )
    }

    @Test
    fun groupInfoNeverShowsCommitQuotaEvenWhenLegacyQuotaFieldsArePresent() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        val sessionScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            val session = MlsGroupSession(LegacyQuotaInfoRepo(), sessionScope)
            val vm = MlsInfoViewModel(session)
            vm.onAction(MlsInfoAction.Open("acct-1", "g-1"))

            val loaded = runBlocking {
                withTimeout(3_000) {
                    vm.state.first { it.known && it.admin.privacyDelay }
                }
            }
            val withTransientRateLimit = loaded.copy(leaveFailure = MlsFailure("rate_limited"))

            compose.setContent {
                RamfluxTheme {
                    MlsInfoScreen(state = withTransientRateLimit, onAction = {})
                }
            }
            // Positive controls: approval and privacy delay rows still render cleanly.
            compose.onNodeWithTag("mls-info-approval").assertExists()
            compose.onNodeWithTag("mls-info-privacy-delay").assertExists()
            // Mandate check: commit quota line never renders even when legacy quotaCommit is populated.
            compose.onNodeWithTag("mls-info-commit-quota").assertDoesNotExist()
            // Transient rate_limited error uses neutral temporary-busy wording, never "limit".
            val errorText = compose.onNodeWithTag("mls-info-leave-error")
                .performScrollTo()
                .fetchSemanticsNode()
                .config
                .getOrNull(SemanticsProperties.Text)
                ?.joinToString("") { it.text }
                .orEmpty()
            assertTrue("Expected temporary busy wording, got: $errorText", errorText.contains("Temporarily busy"))
            assertFalse("Must never mention limit: $errorText", errorText.contains("limit", ignoreCase = true))
        } finally {
            sessionScope.cancel()
            Dispatchers.resetMain()
        }
    }
}
