// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.android

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import kotlinx.collections.immutable.persistentListOf
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.ramflux.designsystem.RamfluxTheme
import org.ramflux.feature.mlsgroups.MlsGroupRowUi
import org.ramflux.feature.mlsgroups.MlsGroupsAction
import org.ramflux.feature.mlsgroups.MlsGroupsScreen
import org.ramflux.feature.mlsgroups.MlsGroupsState
import org.ramflux.feature.mlsgroups.MlsLinkActions
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ConversationControlsAppUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val noOpLinks = object : MlsLinkActions {
        override fun copy(link: String) = Unit
        override fun share(link: String) = Unit
        override fun paste(): String? = null
    }

    private fun sampleGroupRow() = MlsGroupRowUi(
        id = "g-1",
        name = "Engineering",
        members = 8L,
        agents = 1L,
        lastActivityAt = 1_797_940_000_000L,
        unread = 3L,
        unreadMentions = 1L,
        snippet = "Alice: Release check",
        catchUp = false
    )

    @Test
    fun mlsGroupsScreenEnglishHasZeroUnreadFilterChipAndSupportsLongPressArchiveHideAndDelete() {
        val groupRow = sampleGroupRow()
        val emitted = mutableListOf<MlsGroupsAction>()
        var state by mutableStateOf(
            MlsGroupsState(
                rows = persistentListOf(groupRow),
                loaded = true
            )
        )
        compose.setContent {
            RamfluxTheme {
                MlsGroupsScreen(state, emitted::add, noOpLinks)
            }
        }

        compose.onNodeWithText("Unread").assertDoesNotExist()
        compose.onNodeWithText("3", useUnmergedTree = true).assertExists()

        compose.onNodeWithTag("mls-group-row-g-1").performTouchInput { longClick() }
        compose.runOnIdle {
            assertEquals(MlsGroupsAction.OpenRowMenu("g-1"), emitted.last())
            state = state.copy(menuGroup = groupRow)
        }
        compose.onNodeWithTag("mls-group-actions-sheet").assertExists()
        compose.onNodeWithText("Archive").assertExists()
        compose.onNodeWithText("Hide conversation").assertExists()
        compose.onNodeWithText("Delete conversation").assertExists()
        compose.onNodeWithTag("mls-group-action-delete").performClick()
        compose.runOnIdle {
            assertEquals(MlsGroupsAction.AskDeleteGroup("g-1"), emitted.last())
            state = state.copy(menuGroup = null, confirmDeleteGroup = groupRow)
        }
        compose.onNodeWithText("Delete conversation?").assertExists()
    }

    @Config(qualifiers = "zh-rCN")
    @Test
    fun mlsGroupsScreenChineseHasZeroUnreadFilterChipAndCanonicalChineseArchiveHideDeleteCopy() {
        val groupRow = sampleGroupRow()
        var state by mutableStateOf(
            MlsGroupsState(
                rows = persistentListOf(groupRow),
                loaded = true,
                menuGroup = groupRow
            )
        )
        compose.setContent {
            RamfluxTheme {
                MlsGroupsScreen(state, {}, noOpLinks)
            }
        }

        compose.onNodeWithText("未读").assertDoesNotExist()
        compose.onNodeWithText("归档").assertExists()
        compose.onNodeWithText("隐藏会话").assertExists()
        compose.onNodeWithText("删除会话").assertExists()
        compose.runOnIdle {
            state = state.copy(menuGroup = null, confirmDeleteGroup = groupRow)
        }
        compose.onNodeWithText("删除此会话？").assertExists()
    }
}
