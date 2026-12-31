// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.designsystem.kit

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.ramflux.designsystem.RamfluxTheme
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Root cause R1: the body of a text bubble must use the full bubble width, with the time on its last line when it fits and
 * on a new line otherwise, and a long hyphenated token must break only after a hyphen.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w393dp-h852dp-mdpi")
class KitInlineMetaTest {
    @get:Rule val compose = createComposeRule()

    @get:Rule val deadline = KitDeadline(60)

    @Test fun metaSharesTheLastLineOnlyWhenItFits() {
        val fits = inlineMetaPlacement(300, 280, 40, 0f, 120f, 40f, 60, 14, 8, rtl = false)
        assertTrue(fits.sameLine)
        assertEquals(280, fits.width)
        assertEquals(40, fits.height)
        assertEquals(220, fits.metaX)
        assertEquals(26, fits.metaY)

        val full = inlineMetaPlacement(300, 296, 40, 0f, 296f, 40f, 60, 14, 8, rtl = false)
        assertFalse("a full last line pushes the meta to a new line", full.sameLine)
        assertEquals(54, full.height)
        assertEquals(40, full.metaY)
        assertEquals(236, full.metaX)

        // A short single line grows the bubble just enough for the meta.
        val short = inlineMetaPlacement(300, 50, 20, 0f, 50f, 20f, 60, 14, 8, rtl = false)
        assertTrue(short.sameLine)
        assertEquals(118, short.width)

        // Right-to-left layouts keep the meta at the end edge (left).
        val rtl = inlineMetaPlacement(300, 280, 40, 160f, 280f, 40f, 60, 14, 8, rtl = true)
        assertTrue(rtl.sameLine)
        assertEquals(0, rtl.metaX)
    }

    @Test fun bodyUsesTheWholeBubbleWidthNotTheWidthBesideTheTime() {
        val body = "Run the shell tool right now with exact command printf and reply with its stdout, then report back."
        compose.setContent {
            RamfluxTheme(dark = false) {
                Box(Modifier.width(393.dp)) {
                    KitBubble(body, time = "4:49 PM", read = true, maxWidth = 300.dp, tag = "b")
                }
            }
        }
        compose.waitForIdle()
        val bubble = compose.onNodeWithTag("b", useUnmergedTree = true).fetchSemanticsNode().size.width
        val bodyWidth = compose.onNodeWithTag("b-body", useUnmergedTree = true).fetchSemanticsNode().size.width
        val meta = compose.onNodeWithTag("b-meta", useUnmergedTree = true).fetchSemanticsNode().size.width
        val padding = (RfMetrics.bubblePadH * 2).toInt()
        val content = bubble - padding
        // The previous Row gave the body at most content - meta - gap on every line.
        val oldCeiling = content - meta - RfMetrics.headerGap.toInt()
        assertTrue("body $bodyWidth must exceed the old ceiling $oldCeiling (content $content)", bodyWidth > oldCeiling)
        assertTrue("body $bodyWidth stays inside content $content", bodyWidth <= content)
    }

    @Test fun hyphenatedTokenBreaksOnlyAfterHyphens() {
        val breaks = lineBreaks("R23-OPPO-LONG-HYPHEN-TOKEN-12345-EDITED")
        assertTrue("the token must wrap in a 160 dp bubble", breaks.isNotEmpty())
        breaks.forEach { (text, end) -> assertEquals("break at $end in '$text' must follow a hyphen", '-', charBefore(text, end)) }
        // Accessibility reads the message as written, without the drawn break opportunities.
        compose.onNodeWithText("R23-OPPO-LONG-HYPHEN-TOKEN-12345-EDITED", useUnmergedTree = true).assertExists()
    }

    @Test fun breakOpportunitiesJoinOnlyAlphanumericSeparators() {
        assertEquals("R23-\u200BOPPO-\u200B12", kitBreakableTokens("R23-OPPO-12"))
        assertEquals("fs/\u200Bread_\u200Bfile", kitBreakableTokens("fs/read_file"))
        // Not between alphanumerics: a dash in prose, a leading minus, a trailing hyphen stay untouched.
        assertEquals("a - b -5 c-", kitBreakableTokens("a - b -5 c-"))
        assertEquals("\u4f60\u597d", kitBreakableTokens("\u4f60\u597d"))
    }

    /** The character a line ends on, skipping the zero-width break opportunity after it. */
    private fun charBefore(text: String, end: Int): Char {
        var index = end
        while (index > 0 && text[index - 1] == '\u200B') index--
        return text[index - 1]
    }

    @Test fun unbreakableTokenStillWrapsSoTheCheckIsSensitive() {
        // Negative control: without hyphens there is no legal break, the breaker must cut inside the token, and the
        // hyphen assertion above would fail for it.
        val breaks = lineBreaks("R23OPPOLONGHYPHENTOKEN12345EDITEDXYZ")
        assertTrue(breaks.isNotEmpty())
        assertTrue(breaks.any { (text, end) -> charBefore(text, end) != '-' })
    }

    private fun lineBreaks(token: String): List<Pair<String, Int>> {
        compose.setContent {
            RamfluxTheme(dark = false) {
                Box(Modifier.width(393.dp)) {
                    KitBubble(token, time = "4:49 PM", maxWidth = 160.dp, tag = "t")
                }
            }
        }
        compose.waitForIdle()
        val node = compose.onNodeWithTag("t-body", useUnmergedTree = true).fetchSemanticsNode()
        val results = mutableListOf<TextLayoutResult>()
        node.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(results)
        val layout = results.single()
        val text = layout.layoutInput.text.text
        return (0 until layout.lineCount - 1).map { line -> text to layout.getLineEnd(line) }
    }
}
