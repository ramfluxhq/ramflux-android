// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.android.shell

import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.ramflux.designsystem.RamfluxTheme
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AppParityFlowTest {
    @get:Rule val compose = createComposeRule()

    @Test(timeout = 30_000)
    fun gatewayShowsSelectedCustomNodeUrlWhenConfigured() {
        compose.setContent {
            RamfluxTheme {
                GatewayScreen(
                    onContinue = {},
                    onChangeNode = {},
                    nodeUrl = "https://custom.example"
                )
            }
        }
        compose.onNodeWithText("Selected node").assertExists()
        compose.onNodeWithText("https://custom.example").assertExists()
        compose.onNodeWithText("Official node").assertDoesNotExist()
    }

    @Test(timeout = 30_000)
    fun moreHubOpensAccountsEntryForAccountSwitching() {
        var opened = ""
        compose.setContent {
            RamfluxTheme {
                MoreHub(DEFAULT_SHELL_ORDER, "", { opened = it }, {}, {})
            }
        }
        compose.onNode(hasScrollAction()).performScrollToNode(hasText("Accounts"))
        compose.onNodeWithText("Accounts").performClick()
        compose.runOnIdle { assertEquals("accounts", opened) }
    }
}
