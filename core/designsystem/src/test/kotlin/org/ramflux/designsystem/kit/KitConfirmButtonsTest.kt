// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.designsystem.kit

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.ramflux.designsystem.RamfluxTheme
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A11: a dialog's buttons never wrap their labels; they sit side by side or stack at full width. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w393dp-h852dp-mdpi")
class KitConfirmButtonsTest {
    @get:Rule val compose = createComposeRule()

    @get:Rule val deadline = KitDeadline(60)

    private fun confirmLines(width: Dp, busy: Boolean, fontScale: Float = 1f): Int {
        compose.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale)) {
                RamfluxTheme(dark = false) {
                    Box(Modifier.width(width)) {
                        KitConfirmPanel(TITLE, BODY, CONFIRM, DISMISS, {}, {}, tag = "d", destructive = true, busy = busy)
                    }
                }
            }
        }
        compose.waitForIdle()
        val node = compose.onNodeWithText(CONFIRM, useUnmergedTree = true).fetchSemanticsNode()
        val results = mutableListOf<TextLayoutResult>()
        node.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(results)
        return results.single().lineCount
    }

    @Test fun clearNotepadLabelStaysOnOneLineIdle() = assertEquals(1, confirmLines(320.dp, busy = false))

    @Test fun clearNotepadLabelStaysOnOneLineBusy() = assertEquals(1, confirmLines(320.dp, busy = true))

    @Test fun clearNotepadLabelStaysOnOneLineBusyAtLargeText() = assertEquals(1, confirmLines(320.dp, busy = true, fontScale = 1.5f))

    @Test fun lineCountIsMeasuredSoAWrapWouldBeCaught() {
        // Negative control: in a frame too narrow even for the stacked layout the idle label wraps, and the check sees it.
        assertTrue(confirmLines(70.dp, busy = false) > 1)
    }

    private companion object {
        const val TITLE = "\u6e05\u7a7a\u8bb0\u4e8b\u672c\uff1f"
        const val BODY = "\u8bb0\u4e8b\u672c\u4e2d\u7684\u6240\u6709\u7b14\u8bb0\u548c\u9644\u4ef6" +
            "\u5c06\u88ab\u6c38\u4e45\u6e05\u9664\u3002"
        const val CONFIRM = "\u6e05\u7a7a\u8bb0\u4e8b\u672c"
        const val DISMISS = "\u53d6\u6d88"
    }
}
