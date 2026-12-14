// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.calls
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.text.intl.LocaleList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.ramflux.data.*
import org.ramflux.designsystem.*
import org.ramflux.feature.calls.impl.R
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
fun callItem() = CallItem(
    "call", "Actual peer", uiText(R.string.calls_incoming), uiText(R.string.calls_incoming_ringing), UiText.DateTime(1700000000),
    ULong.MAX_VALUE, UiText.Unsigned(ULong.MAX_VALUE), null, null, null, true, true, true, live = true, conversationId = "conv-1"
)

@OptIn(ExperimentalTestApi::class, ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CallsScreenTest {
    @get:Rule val compose = createComposeRule()

    @Test fun fixedIncomingActionsCarryExactSequenceAndAnswerOpensTheCallScreen() {
        val row = callItem()
        val actions = mutableListOf<CallsAction>()
        compose.setContent {
            RamfluxTheme {
                CallsScreen(
                    CallsState(selected = row, rows = persistentListOf(row), fresh = true),
                    actions::add
                )
            }
        }
        compose.onNodeWithText("Actual peer").assertExists()
        compose.onNodeWithText("Decline call").assertIsDisplayed().performClick()
        compose.onNodeWithText("Answer").assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(listOf(CallsAction.End("call", ULong.MAX_VALUE, true), CallsAction.Open("call")), actions) }
    }

    @Test fun actualReducerHistoryAndSignalReasonsRenderInBothLocalesWithoutRefetch() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        var locale by mutableStateOf("en")
        val repo = FakeCalls().apply {
            reading = { ClientResult.Ready(listOf(callRecord(8u, CallPhase.ENDED).copy(endReason = "answered_elsewhere"))) }
        }
        val session = FakeCallSession()
        val vm = CallsViewModel(repo, FakeCallAccounts(), session)
        var rendered by mutableStateOf(CallsState())
        try {
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect { rendered = it } }
            runCurrent()
            vm.onAction(CallsAction.Visible(true))
            runCurrent()
            compose.setContent {
                DeviceConfigurationOverride(DeviceConfigurationOverride.Locales(LocaleList(locale))) {
                    RamfluxTheme { CallsScreen(rendered, vm::onAction) }
                }
            }
            compose.onNodeWithText("Answered on another device").assertExists()
            compose.runOnIdle { locale = "zh-CN" }
            compose.onNodeWithText("已在其他设备接听").assertExists()
            for ((reason, label) in listOf("completed" to "通话已完成", "cancelled" to "通话已取消")) {
                repo.reading = { ClientResult.Ready(listOf(callRecord())) }
                repo.signaling = { ClientResult.Ready(it.expected.copy(phase = CallPhase.ENDED, sequence = 8u, endReason = reason)) }
                vm.onAction(CallsAction.Refresh)
                runCurrent()
                assertEquals(7uL, rendered.rows.single().sequence)
                vm.onAction(CallsAction.Select("call"))
                vm.onAction(CallsAction.End("call", 7u, true))
                runCurrent()
                assertEquals(8uL, rendered.selected?.sequence)
                compose.onNodeWithText(label).assertExists()
            }
        } finally {
            vm.onAction(CallsAction.Visible(false))
            session.background()
            runCurrent()
            Dispatchers.resetMain()
        }
    }

    @Test fun chineseReadFailureDoesNotClaimEmptyHistory() {
        compose.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.Locales(LocaleList("zh-CN"))) {
                RamfluxTheme { CallsScreen(CallsState(problem = uiText(org.ramflux.core.designsystem.R.string.failure_generic)), {}) }
            }
        }
        compose.onNodeWithText("无法读取通话").assertExists()
        compose.onNodeWithText("暂无通话记录").assertDoesNotExist()
    }

    @Test fun actualViewModelLocaleSwitchReformatsHostLabelsWithoutAnotherRead() {
        var locale by mutableStateOf("en")
        val repo = FakeCalls()
        val vm = CallsViewModel(repo, FakeCallAccounts(), FakeCallSession())
        vm.onAction(CallsAction.Visible(true))
        compose.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.Locales(LocaleList(locale))) {
                val state by vm.state.collectAsState()
                RamfluxTheme { CallsScreen(state, vm::onAction) }
            }
        }
        compose.waitUntil(5_000) { vm.state.value.loaded }
        val reads = repo.reads
        compose.runOnIdle { locale = "zh-CN" }
        compose.onNodeWithText("通话记录").assertExists()
        compose.onNodeWithText("peer").assertExists()
        compose.runOnIdle { assertEquals(reads, repo.reads) }
        vm.onAction(CallsAction.Visible(false))
    }

    @Test fun accountSubtitleIsNotDuplicatedAndBusyDoesNotFlashLoadingOverlay() {
        val row = callItem()
        val actions = mutableListOf<CallsAction>()
        compose.setContent {
            RamfluxTheme {
                CallsScreen(
                    CallsState(
                        account = "alice@node",
                        loaded = true,
                        loading = true,
                        busy = true,
                        rows = persistentListOf(row)
                    ),
                    actions::add
                )
            }
        }
        compose.onAllNodesWithText("alice@node").assertCountEquals(1)
        compose.onNodeWithText("Loading calls…").assertDoesNotExist()
        compose.onNodeWithTag("calls-start").assertDoesNotExist()
        compose.onNodeWithTag("call").performClick()
        compose.runOnIdle { assertEquals(listOf(CallsAction.Open("call")), actions) }
    }

    @Test fun endedCallDetailShowsCallAgainAction() {
        val ended = callItem().copy(canDecline = false, canHangup = false, incoming = false, live = false)
        val actions = mutableListOf<CallsAction>()
        compose.setContent {
            RamfluxTheme {
                CallsScreen(
                    CallsState(selected = ended, rows = persistentListOf(ended), loaded = true, fresh = true),
                    actions::add
                )
            }
        }
        compose.onNodeWithTag("calls-call-again").performClick()
        compose.runOnIdle { assertEquals(listOf(CallsAction.CallAgain("conv-1")), actions) }
    }
}
