// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.designsystem.kit

import androidx.compose.ui.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KitMarkdownTest {
    @Test fun plainMessagesDoNotTriggerMarkdown() {
        assertFalse(hasMarkdownSyntax("Hello there!"))
        assertFalse(hasMarkdownSyntax("Let's meet at 3:00 PM tomorrow."))
        assertFalse(hasMarkdownSyntax("2 * 3 * 4 = 24"))
        assertFalse(hasMarkdownSyntax("Price is 100-200 USD"))
        assertFalse(hasMarkdownSyntax(""))
    }

    @Test fun blockAndInlineMarkdownAreDetected() {
        assertTrue(hasMarkdownSyntax("# Summary"))
        assertTrue(hasMarkdownSyntax("Use **bold** text"))
        assertTrue(hasMarkdownSyntax("Run `rf status` now"))
        assertTrue(hasMarkdownSyntax("This is *italic* text"))
        assertTrue(hasMarkdownSyntax("- first item"))
        assertTrue(hasMarkdownSyntax("1. numbered step"))
        assertTrue(hasMarkdownSyntax("> quoted line"))
        assertTrue(hasMarkdownSyntax("---"))
        assertTrue(hasMarkdownSyntax("```kotlin\nval x = 1\n```"))
        assertTrue(hasMarkdownSyntax("| A | B |\n| --- | ---: |\n| 1 | 2 |"))
    }

    @Test fun parseProducesHeadingsListsQuotesRulesTablesAndCode() {
        val sample = """
            # Title
            ## Subtitle
            > Note here
            - Alpha
            1. First
            ---
            | Metric | Value |
            | :--- | ---: |
            | Latency | 12 |
            ```json
            {"ok": true}
            ```
            Tail paragraph
        """.trimIndent()
        val blocks = parseKitMarkdown(sample)
        assertEquals(9, blocks.size)
        assertEquals(KitMarkdownBlock.Heading(1, "Title"), blocks[0])
        assertEquals(KitMarkdownBlock.Heading(2, "Subtitle"), blocks[1])
        assertEquals(KitMarkdownBlock.Quote("Note here"), blocks[2])
        assertEquals(KitMarkdownBlock.ListItem("Alpha", null), blocks[3])
        assertEquals(KitMarkdownBlock.ListItem("First", "1."), blocks[4])
        assertEquals(KitMarkdownBlock.HorizontalRule, blocks[5])
        assertEquals(
            KitMarkdownBlock.Table(
                headers = listOf("Metric", "Value"),
                aligns = listOf(KitTableAlign.Start, KitTableAlign.End),
                rows = listOf(listOf("Latency", "12"))
            ),
            blocks[6]
        )
        assertEquals(KitMarkdownBlock.CodeBlock("json", "{\"ok\": true}"), blocks[7])
        assertEquals(KitMarkdownBlock.Paragraph("Tail paragraph"), blocks[8])
    }

    @Test fun inlineFormatterParsesBoldItalicAndCodeSpans() {
        val formatted = formatMarkdownInline("Hello **bold** and *italic* and `code`", Color.Gray)
        assertEquals("Hello bold and italic and code", formatted.text)
        assertEquals(3, formatted.spanStyles.size)
    }
}
