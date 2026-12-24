// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.android.shell

import android.content.Intent
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.ramflux.designsystem.RamfluxTheme
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class GatewayScreenTest {
    @get:Rule val compose = createComposeRule()

    @Test(timeout = 30_000)
    fun continueOpensWelcomeAndChangeNodeIsPresent() {
        var step = ""
        compose.setContent {
            RamfluxTheme {
                GatewayScreen({ step = "welcome" }, { step = "node" })
            }
        }
        compose.onNodeWithText("Official node").assertExists()
        compose.onNodeWithText("Continue").performClick()
        compose.runOnIdle { assertEquals("welcome", step) }
        compose.onNodeWithText("Change node").assertExists()
    }

    @Test(timeout = 30_000)
    fun welcomeScreenLegalLinksOpenCanonicalRoutes() {
        compose.setContent {
            RamfluxTheme {
                WelcomeScreen({}, {}, {}, {})
            }
        }
        val shadowApp = Shadows.shadowOf(RuntimeEnvironment.getApplication())
        compose.onNodeWithTag("startup-terms-link").performClick()
        val termsIntent = shadowApp.nextStartedActivity
        assertEquals(Intent.ACTION_VIEW, termsIntent.action)
        assertEquals("https://ramflux.org/terms", termsIntent.dataString)

        compose.onNodeWithTag("startup-privacy-link").performClick()
        val privacyIntent = shadowApp.nextStartedActivity
        assertEquals(Intent.ACTION_VIEW, privacyIntent.action)
        assertEquals("https://ramflux.org/privacy", privacyIntent.dataString)
    }
}
