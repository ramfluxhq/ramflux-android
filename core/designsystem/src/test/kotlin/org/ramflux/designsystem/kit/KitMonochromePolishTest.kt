// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.designsystem.kit

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.ramflux.designsystem.RamfluxTheme
import org.ramflux.generated.RFDesign
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w393dp-h852dp-mdpi")
class KitMonochromePolishTest {
    @get:Rule val compose = createComposeRule()

    @Test fun warmNeutralOutgoingBubbleTokensReplaceSlateIndigo() {
        assertEquals(Color(0xFF161920), RFDesign.light.outgoing)
        assertEquals(Color(0xFFA7AEBC), RFDesign.light.outgoing_meta)
        assertEquals(Color(0xFF242934), RFDesign.light.outgoing_quote)
        assertEquals(Color(0xFF252A36), RFDesign.dark.outgoing)
        assertEquals(Color(0xFF9CA4B3), RFDesign.dark.outgoing_meta)
        assertEquals(Color(0xFF343B4B), RFDesign.dark.outgoing_quote)

        // Negative controls: legacy RVT-2 slate-indigo hexes must never remain.
        assertNotEquals(Color(0xFF2B3550), RFDesign.light.outgoing)
        assertNotEquals(Color(0xFF2E3A5C), RFDesign.dark.outgoing)
    }

    @Test fun inlineCodeAndCodeBlockPalettesUseTranslucentWhiteOnDarkBubbles() {
        val darkPill = inlineCodePillStyle(onDarkBubble = true, theme = RFDesign.light)
        assertEquals(1f, darkPill.pillFill.red, 0.001f)
        assertEquals(1f, darkPill.pillFill.green, 0.001f)
        assertEquals(1f, darkPill.pillFill.blue, 0.001f)
        assertTrue("dark inline code alpha must be translucent (~0.14)", darkPill.pillFill.alpha in 0.10f..0.18f)

        val lightPill = inlineCodePillStyle(onDarkBubble = false, theme = RFDesign.light)
        assertEquals(RFDesign.light.surface, lightPill.pillFill)
        assertNotEquals(darkPill.pillFill, lightPill.pillFill)

        val darkBlock = codeBlockPalette(
            onDarkBubble = true,
            theme = RFDesign.light,
            textColor = RFDesign.light.outgoing_text,
            metaColor = RFDesign.light.outgoing_meta
        )
        assertTrue("dark code block container must be translucent white", darkBlock.containerBg.alpha in 0.10f..0.13f)
        assertEquals(RFDesign.light.outgoing_text, darkBlock.codeInk)

        val lightBlock = codeBlockPalette(
            onDarkBubble = false,
            theme = RFDesign.light,
            textColor = RFDesign.light.text,
            metaColor = RFDesign.light.incoming_meta
        )
        assertEquals(RFDesign.light.surface, lightBlock.containerBg)
        assertEquals(RFDesign.light.text, lightBlock.codeInk)
    }

    @Test fun multilineInlineCodeProducesSeparatedRoundedPillsWithoutRawBackgroundSlabs() {
        val prompt =
            "Run the shell tool right now with exact command `printf 'SAMPLE-SINGLE-APPROVAL-21397\\n'` " +
                "and reply with its stdout."
        val formatted = formatMarkdownInline(prompt, Color.Unspecified, (17f * 0.88f).sp)
        val codeSpans = formatted.getStringAnnotations(INLINE_CODE_TAG, 0, formatted.length)
        assertEquals(1, codeSpans.size)
        // Negative control: inline code must NOT carry an opaque SpanStyle.background slab.
        assertTrue(formatted.spanStyles.all { it.item.background == Color.Unspecified })

        var capturedLayout: TextLayoutResult? = null
        compose.setContent {
            RamfluxTheme(dark = false) {
                Box(Modifier.width(240.dp)) {
                    Text(
                        text = formatMarkdownInline(kitBreakableTokens(prompt), Color.Unspecified, (17f * 0.88f).sp),
                        style = kitStyle(17f, FontWeight.Normal, RFDesign.light.outgoing_text, RfMetrics.lineBubbleInlineCode),
                        onTextLayout = { capturedLayout = it }
                    )
                }
            }
        }
        compose.waitForIdle()
        val layout = requireNotNull(capturedLayout)
        val breakableRanges = layout.layoutInput.text.getStringAnnotations(INLINE_CODE_TAG, 0, layout.layoutInput.text.length)
        assertEquals(1, breakableRanges.size)
        val range = breakableRanges.single()

        val rects = computeInlineCodePillRects(
            layoutResult = layout,
            start = range.start,
            end = range.end,
            padHPx = 2.5f,
            insetVPx = 2f,
            maxWidth = layout.size.width.toFloat()
        )
        assertTrue("long inline code must wrap into multiple per-line pills (got ${rects.size})", rects.size >= 2)
        for (index in 0 until rects.lastIndex) {
            assertTrue(
                "wrapped inline code pills must stay vertically separated: " +
                    "line $index bottom=${rects[index].bottom}, next top=${rects[index + 1].top}",
                rects[index + 1].top > rects[index].bottom
            )
        }

        // Negative control: zero vertical inset removes the separation gap between wrapped lines.
        val uninset = computeInlineCodePillRects(
            layoutResult = layout,
            start = range.start,
            end = range.end,
            padHPx = 2.5f,
            insetVPx = 0f,
            maxWidth = layout.size.width.toFloat()
        )
        assertEquals(rects.size, uninset.size)
        assertTrue(uninset[1].top - uninset[0].bottom < rects[1].top - rects[0].bottom)
    }

    @Test fun multilineBacktickBlockParsesIntoCodeBlock() {
        val sample = "`line one\nline two`"
        assertTrue(hasMarkdownSyntax(sample))
        val blocks = parseKitMarkdown(sample)
        assertEquals(listOf(KitMarkdownBlock.CodeBlock("", "line one\nline two")), blocks)

        // Negative control: single unclosed backtick does not falsely turn plain text into a code block.
        assertFalse(hasMarkdownSyntax("plain `unclosed line\nsecond plain line"))
    }

    @Test fun avatarShapesSeparateAgentsFromPeopleAndGroupsAndGlyphSizeNeverOverflows() {
        val agentShape = avatarShapeFor(KitAvatarKind.Agent, 36f)
        val personShape = avatarShapeFor(KitAvatarKind.Person, 36f)
        val channelShape = avatarShapeFor(KitAvatarKind.Channel, 36f)

        assertTrue("AI agents must use rounded square shape", agentShape is RoundedCornerShape)
        assertNotEquals(CircleShape, agentShape)
        assertEquals(CircleShape, personShape)
        assertEquals(CircleShape, channelShape)

        // Non-standard avatar sizes (e.g. 32 dp mention row) must compute a strictly smaller glyph than the container.
        for (size in listOf(20f, 32f, 40f, 56f)) {
            val glyph = agentGlyph(size)
            assertTrue("glyph ($glyph) must fit inside avatar ($size)", glyph in (size * 0.4f)..(size * 0.7f))
        }
    }

    @Test fun composerRendersCircularTonalAttachDiscWithinCompactBarHeight() {
        compose.setContent {
            RamfluxTheme(dark = false) {
                KitComposer("", {}, "Message", {}, {}, tag = "composer")
            }
        }
        compose.onNodeWithTag("composer", useUnmergedTree = true).assertHeightIsEqualTo(60.dp)
        compose.onNodeWithTag("composer-attach", useUnmergedTree = true).assertHeightIsEqualTo(48.dp)
        compose.onNodeWithTag("composer-attach-disc", useUnmergedTree = true)
            .assertWidthIsEqualTo(36.dp)
            .assertHeightIsEqualTo(36.dp)
    }
}
