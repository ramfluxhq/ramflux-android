// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.conversations

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.Locales
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.text.intl.LocaleList
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.ramflux.data.ClientResult
import org.ramflux.data.ConversationPage
import org.ramflux.data.ConversationPreview
import org.ramflux.data.ConversationSummary
import org.ramflux.designsystem.RamfluxTheme
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalTestApi::class, ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class VoiceNotePreviewLocaleTest {
    @get:Rule val compose = createComposeRule()

    @Test fun dmGroupAndRegularAttachmentPreviewsRenderLocalizedAcrossEnglishAndChinese() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val directory = FakeConversationDirectory().apply {
                response = {
                    ClientResult.Ready(
                        ConversationPage(
                            rows = listOf(
                                ConversationSummary(
                                    id = "c-dm-vn",
                                    title = "Alice",
                                    unread = 1u,
                                    archived = false,
                                    isUnread = true,
                                    preview = ConversationPreview.VoiceNote("0:12", 12_400L)
                                ),
                                ConversationSummary(
                                    id = "c-grp-vn",
                                    title = "Core Team",
                                    unread = 0u,
                                    archived = false,
                                    isUnread = false,
                                    group = true,
                                    groupId = "g1",
                                    preview = ConversationPreview.VoiceNote("0:01", 450L, author = "Bob")
                                ),
                                ConversationSummary(
                                    id = "c-att",
                                    title = "Carol",
                                    unread = 0u,
                                    archived = false,
                                    isUnread = false,
                                    preview = ConversationPreview.Attachment
                                )
                            ),
                            nextCursor = null
                        )
                    )
                }
            }
            val vm = ConversationsViewModel(directory, FakeConversationAccounts(), FakeConversationSession()).also {
                it.work = UnconfinedTestDispatcher(testScheduler)
            }
            val collectJob = launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect() }
            runCurrent()
            val projectedState = vm.state.value
            assertEquals(3, projectedState.rows.size)
            collectJob.cancel()

            var locale by mutableStateOf("en")
            compose.setContent {
                DeviceConfigurationOverride(DeviceConfigurationOverride.Locales(LocaleList(locale))) {
                    RamfluxTheme {
                        ConversationsScreen(projectedState, {})
                    }
                }
            }
            compose.onNodeWithText("Voice message (0:12)", substring = true).assertExists()
            compose.onNodeWithText("Voice message (0:01)", substring = true).assertExists()
            compose.onNodeWithText("Attachment", substring = true).assertExists()

            compose.runOnIdle { locale = "zh-CN" }
            compose.onNodeWithText("语音消息 (0:12)", substring = true).assertExists()
            compose.onNodeWithText("语音消息 (0:01)", substring = true).assertExists()
            compose.onNodeWithText("附件", substring = true).assertExists()
        } finally {
            Dispatchers.resetMain()
        }
    }
}
