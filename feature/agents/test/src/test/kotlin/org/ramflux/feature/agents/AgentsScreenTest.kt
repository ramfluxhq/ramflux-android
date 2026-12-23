// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.agents
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.text.intl.LocaleList
import kotlinx.collections.immutable.persistentListOf
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.ramflux.designsystem.*
import org.ramflux.feature.agents.impl.R
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AgentsScreenTest {
    @get:Rule val compose = createComposeRule()
    private val nova = AgentRow("nova", "Nova", "Research partner", "orbit", uiText(R.string.agents_status_active), true)
    private val profile = AgentProfile(
        nova,
        "orbit",
        uiText(R.string.agents_role_named),
        uiText(R.string.agents_access_owner),
        uiText(R.string.agents_access_contacts)
    )

    @Test fun rowsEmitSelectionAndNoCreationIsOffered() {
        val actions = mutableListOf<AgentsAction>()
        compose.setContent {
            RamfluxTheme {
                AgentsScreen(
                    AgentsState(loaded = true, loadedCount = 1, rows = persistentListOf(nova)),
                    actions::add,
                    rooted = true
                )
            }
        }
        compose.onNodeWithTag("agent:nova").performClick()
        compose.onNodeWithText("Create Agent").assertDoesNotExist()
        compose.runOnIdle { assertEquals(AgentsAction.Select("nova"), actions.last()) }
    }

    @Test fun profileOffersMessageEditAndDeleteWithReadOnlyAccess() {
        val actions = mutableListOf<AgentsAction>()
        compose.setContent {
            RamfluxTheme { AgentsScreen(AgentsState(page = AgentsPage.PROFILE, loaded = true, selected = profile), actions::add) }
        }
        compose.onNodeWithText("Only you").assertExists()
        compose.onNode(hasScrollAction()).performScrollToNode(hasTestTag("agent-message"))
        compose.onNodeWithTag("agent-message").performClick()
        compose.onNode(hasScrollAction()).performScrollToNode(hasTestTag("agent-edit"))
        compose.onNodeWithTag("agent-edit").performClick()
        compose.onNode(hasScrollAction()).performScrollToNode(hasTestTag("agent-delete"))
        compose.onNodeWithTag("agent-delete").performClick()
        compose.runOnIdle { assertEquals(listOf(AgentsAction.Message, AgentsAction.Edit, AgentsAction.Delete), actions) }
    }

    @Test fun chineseEmptyDirectoryPointsToTheDesktopAndFailureIsNotEmpty() {
        compose.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.Locales(LocaleList("zh-CN"))) {
                RamfluxTheme { AgentsScreen(AgentsState(loaded = true), {}, rooted = true) }
            }
        }
        compose.onNodeWithText("还没有智能体").assertExists()
        compose.onNodeWithText("请在桌面端创建智能体").assertExists()
    }

    @Test fun failedFirstReadShowsRetryNotTheEmptyState() {
        val actions = mutableListOf<AgentsAction>()
        compose.setContent {
            RamfluxTheme {
                AgentsScreen(
                    AgentsState(problem = uiText(org.ramflux.core.designsystem.R.string.failure_generic)),
                    actions::add,
                    rooted = true
                )
            }
        }
        compose.onNodeWithTag("agents-empty").assertDoesNotExist()
        compose.onNodeWithTag("agents-skeleton").assertDoesNotExist()
        compose.onNodeWithTag("agents-retry").performClick()
        compose.runOnIdle { assertEquals(AgentsAction.Refresh, actions.last()) }
    }

    @Test fun initialLoadingShowsSkeletonAndNotRetryButton() {
        compose.setContent {
            RamfluxTheme {
                AgentsScreen(
                    AgentsState(loading = true, loaded = false),
                    {},
                    rooted = true
                )
            }
        }
        compose.onAllNodesWithTag("agents-skeleton").assertCountEquals(4)
        compose.onNodeWithTag("agents-retry").assertDoesNotExist()
    }

    @Test fun pendingCreationWithDecisionOffersApproveAndDeclineActions() {
        val actions = mutableListOf<AgentsAction>()
        compose.setContent {
            RamfluxTheme {
                AgentsScreen(
                    AgentsState(
                        loaded = true,
                        loadedCount = 1,
                        rows = persistentListOf(nova),
                        pending = PendingRow(
                            id = "request-1",
                            name = "Planner",
                            state = uiText(R.string.agents_pending_waiting),
                            expiry = null,
                            canDecide = true
                        )
                    ),
                    actions::add,
                    rooted = true
                )
            }
        }
        compose.onNodeWithTag("agents-pending-approve", useUnmergedTree = true).performClick()
        compose.onNodeWithTag("agents-pending-decline", useUnmergedTree = true).performClick()
        compose.runOnIdle {
            assertEquals(listOf(AgentsAction.ApprovePending, AgentsAction.DeclinePending), actions)
        }
    }

    @Test fun busyMutationOnLoadedListDoesNotFlashLoadingOverlayAndLoadMoreUsesKitButton() {
        val actions = mutableListOf<AgentsAction>()
        compose.setContent {
            RamfluxTheme {
                AgentsScreen(
                    AgentsState(
                        loaded = true,
                        loadedCount = 1,
                        busy = true,
                        hasMore = true,
                        rows = persistentListOf(nova)
                    ),
                    actions::add,
                    rooted = true
                )
            }
        }
        compose.onNodeWithText("Working…").assertDoesNotExist()
        compose.runOnIdle { actions.clear() }
        compose.onNodeWithTag("agents-more").performClick()
        compose.runOnIdle { assertEquals(listOf(AgentsAction.More()), actions) }
    }

    @Test fun blankResponsibilityOmitsMiddleDotAndUnnamedAgentHidesRawAnchor() {
        val rawAnchor = "8RhfVrE9rW-hosted-stub-anchor"
        val stub = AgentRow(rawAnchor, "", "", "bot", uiText(R.string.agents_status_active), true)
        val named = AgentRow("nova", "Nova", "研究搭档", "orbit", uiText(R.string.agents_status_active), true)
        compose.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.Locales(LocaleList("zh-CN"))) {
                RamfluxTheme {
                    AgentsScreen(
                        AgentsState(loaded = true, loadedCount = 2, rows = persistentListOf(stub, named)),
                        {},
                        rooted = true
                    )
                }
            }
        }
        compose.onNodeWithText("未命名智能体").assertExists()
        compose.onNodeWithText(rawAnchor, substring = true).assertDoesNotExist()
        // Blank responsibility renders status directly with no leading " · ".
        compose.onNodeWithText("使用中").assertExists()
        compose.onNodeWithText(" · 使用中").assertDoesNotExist()
        // Positive control: non-blank responsibility keeps " · " separator before status.
        compose.onNodeWithText("研究搭档", substring = true).assertExists()
        compose.onNodeWithText(" · 使用中", substring = true).assertExists()
    }

    @Test fun syncingUnnamedProfileOmitsEmptyResponsibilityDisablesEditAndShowsUnnamedDeleteTarget() {
        val rawAnchor = "8RhfVrE9rW-hosted-stub-anchor"
        val stubRow = AgentRow(rawAnchor, "", "", "bot", uiText(R.string.agents_status_active), true)
        val stubProfile = AgentProfile(
            stubRow,
            "",
            uiText(R.string.agents_status_syncing),
            uiText(R.string.agents_status_syncing),
            uiText(R.string.agents_status_syncing)
        )
        compose.setContent {
            RamfluxTheme {
                AgentsScreen(
                    AgentsState(
                        page = AgentsPage.PROFILE,
                        loaded = true,
                        selected = stubProfile,
                        selectedSyncing = true,
                        notice = uiText(R.string.agents_syncing_details)
                    ),
                    {}
                )
            }
        }
        compose.onNodeWithTag("agent-name").assertTextEquals("Unnamed agent")
        compose.onNodeWithText(rawAnchor, substring = true).assertDoesNotExist()
        compose.onNodeWithText("Responsibility").assertDoesNotExist()
        compose.onNodeWithTag("agents-notice").assertExists()
        compose.onNode(hasScrollAction()).performScrollToNode(hasTestTag("agent-edit"))
        compose.onNodeWithTag("agent-edit").assertIsNotEnabled()
        compose.onNodeWithTag("agent-message").assertIsEnabled()
        compose.onNode(hasScrollAction()).performScrollToNode(hasTestTag("agent-delete"))
        compose.onNodeWithTag("agent-delete").assertIsEnabled()
    }

    @Test fun deleteReviewForUnnamedAgentRendersLocalizedFallbackInsteadOfBlank() {
        val stubRow = AgentRow("8RhfVrE9rW-hosted-stub-anchor", "", "", "bot", uiText(R.string.agents_status_active), true)
        val stubProfile = AgentProfile(
            stubRow,
            "",
            uiText(R.string.agents_role_named),
            uiText(R.string.agents_access_owner),
            uiText(R.string.agents_access_owner)
        )
        compose.setContent {
            RamfluxTheme {
                AgentsScreen(
                    AgentsState(
                        page = AgentsPage.PROFILE,
                        loaded = true,
                        selected = stubProfile,
                        review = AgentReview(
                            uiText(R.string.agents_delete),
                            "",
                            uiText(R.string.agents_delete_explanation),
                            "Work"
                        )
                    ),
                    {}
                )
            }
        }
        compose.onAllNodesWithText("Unnamed agent").assertCountEquals(2)
        compose.onNodeWithText("8RhfVrE9rW-hosted-stub-anchor", substring = true).assertDoesNotExist()
    }

    @Test fun pendingCreationCardShowsDecodedDetailsWhenPresentAndFallbackWhenAbsent() {
        compose.setContent {
            RamfluxTheme {
                AgentsScreen(
                    AgentsState(
                        loaded = true,
                        loadedCount = 1,
                        rows = persistentListOf(nova),
                        pending = PendingRow(
                            id = "request-rich",
                            name = "Planner",
                            state = uiText(R.string.agents_pending_waiting),
                            expiry = null,
                            canDecide = true,
                            model = "acme / reasoner-1",
                            responsibility = "Triages PRs",
                            desktopDeviceId = "desk-42"
                        )
                    ),
                    {},
                    rooted = true
                )
            }
        }
        compose.onNodeWithText("Triages PRs", substring = true).assertExists()
        compose.onNodeWithText("acme / reasoner-1", substring = true).assertExists()
        compose.onNodeWithText("desk-42", substring = true).assertExists()
    }

    @Test fun pendingCreationCardWithoutDecodedDetailsShowsPlainFallback() {
        compose.setContent {
            RamfluxTheme {
                AgentsScreen(
                    AgentsState(
                        loaded = true,
                        loadedCount = 1,
                        rows = persistentListOf(nova),
                        pending = PendingRow(
                            id = "request-plain",
                            name = "Planner",
                            state = uiText(R.string.agents_pending_waiting),
                            expiry = null,
                            canDecide = true
                        )
                    ),
                    {},
                    rooted = true
                )
            }
        }
        compose.onNodeWithText("Allow your desktop to register and host this agent under your account.").assertExists()
        compose.onNodeWithText("Model:", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Desktop:", substring = true).assertDoesNotExist()
    }
}
