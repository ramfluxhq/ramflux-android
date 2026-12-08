// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.designsystem.kit

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Constraints
import kotlinx.coroutines.delay
import org.ramflux.core.designsystem.R
import org.ramflux.designsystem.LocalRFTheme
import org.ramflux.designsystem.UntrustedKind

enum class KitTableAlign { Start, Center, End }

sealed interface KitMarkdownBlock {
    data class Heading(val level: Int, val text: String) : KitMarkdownBlock
    data class Paragraph(val text: String) : KitMarkdownBlock
    data class Quote(val text: String) : KitMarkdownBlock
    data class ListItem(val text: String, val marker: String? = null) : KitMarkdownBlock
    data object HorizontalRule : KitMarkdownBlock
    data class Table(
        val headers: List<String>,
        val aligns: List<KitTableAlign>,
        val rows: List<List<String>>
    ) : KitMarkdownBlock
    data class CodeBlock(val language: String, val code: String) : KitMarkdownBlock
}

/**
 * Returns true when [text] contains Markdown block or inline syntax that benefits from [KitMarkdown].
 * Plain chat messages return false so they render identically through [KitText].
 */
fun hasMarkdownSyntax(text: String): Boolean {
    if (text.isEmpty()) return false
    val lines = splitLines(text)
    for (i in lines.indices) {
        val line = lines[i]
        val trimmed = line.trim()
        if (isFenceLine(trimmed)) return true
        if (isHorizontalRule(trimmed)) return true
        if (headingLevel(line) != null) return true
        if (isQuoteLine(line)) return true
        if (unorderedListContent(trimmed) != null) return true
        if (orderedListParts(trimmed) != null) return true
        if (trimmed.indexOf(CHAR_PIPE) >= 0 && i + 1 < lines.size && parseTableSeparator(lines[i + 1]) != null) {
            return true
        }
        if (hasInlineMarkdown(line)) return true
    }
    return false
}

/** Parses [text] into safe, flat Markdown blocks (headings, lists, quotes, rules, GFM tables, fenced code). */
fun parseKitMarkdown(text: String): List<KitMarkdownBlock> {
    val blocks = ArrayList<KitMarkdownBlock>()
    val lines = splitLines(text)
    var i = 0
    while (i < lines.size) {
        val line = lines[i]
        val trimmed = line.trim()
        when {
            isFenceLine(trimmed) -> {
                val language = trimmed.substring(FENCE_LEN).trim().lowercase()
                val codeLines = ArrayList<String>()
                i++
                while (i < lines.size && !isFenceLine(lines[i].trim())) {
                    codeLines.add(lines[i])
                    i++
                }
                blocks.add(KitMarkdownBlock.CodeBlock(language, codeLines.joinToString(CHAR_LF.toString())))
            }
            isHorizontalRule(trimmed) -> blocks.add(KitMarkdownBlock.HorizontalRule)
            trimmed.indexOf(CHAR_PIPE) >= 0 && i + 1 < lines.size && parseTableSeparator(lines[i + 1]) != null -> {
                val headers = splitTableRow(trimmed)
                val aligns = parseTableSeparator(lines[i + 1]).orEmpty()
                i++
                val rows = ArrayList<List<String>>()
                while (i + 1 < lines.size) {
                    val next = lines[i + 1].trim()
                    if (next.indexOf(CHAR_PIPE) < 0) break
                    i++
                    rows.add(splitTableRow(next))
                }
                blocks.add(KitMarkdownBlock.Table(headers, aligns, rows))
            }
            headingLevel(line) != null -> {
                val level = headingLevel(line) ?: 3
                val content = line.trimStart().dropWhile { it == CHAR_HASH }.trimStart()
                blocks.add(KitMarkdownBlock.Heading(level.coerceIn(1, 3), content))
            }
            isQuoteLine(line) -> {
                val start = line.indexOf(CHAR_GT)
                val after = line.substring(start + 1).let { if (it.startsWith(CHAR_SPACE)) it.substring(1) else it }
                blocks.add(KitMarkdownBlock.Quote(after))
            }
            unorderedListContent(trimmed) != null -> {
                blocks.add(KitMarkdownBlock.ListItem(unorderedListContent(trimmed).orEmpty()))
            }
            orderedListParts(trimmed) != null -> {
                val parts = orderedListParts(trimmed)!!
                blocks.add(KitMarkdownBlock.ListItem(parts.second, marker = parts.first))
            }
            trimmed.isNotEmpty() -> blocks.add(KitMarkdownBlock.Paragraph(line))
        }
        i++
    }
    return blocks
}

/** Formats safe inline Markdown (**bold**, *italic*, `code`) over bidi-sanitized untrusted text. */
fun formatMarkdownInline(source: String, codeBackground: Color): AnnotatedString {
    val text = untrustedDisplay(source, UntrustedKind.Excerpt)
    return buildAnnotatedString {
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            when {
                ch == CHAR_BACKTICK -> {
                    val end = text.indexOf(CHAR_BACKTICK, i + 1)
                    if (end > i + 1) {
                        withStyle(SpanStyle(fontFamily = RfFonts.mono, background = codeBackground)) {
                            append(text.substring(i + 1, end))
                        }
                        i = end + 1
                    } else {
                        append(ch)
                        i++
                    }
                }
                ch == CHAR_STAR && i + 1 < text.length && text[i + 1] == CHAR_STAR -> {
                    val end = findDoubleStar(text, i + 2)
                    if (end > i + 2) {
                        withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) {
                            append(text.substring(i + 2, end))
                        }
                        i = end + 2
                    } else {
                        append(ch)
                        i++
                    }
                }
                ch == CHAR_STAR && i + 1 < text.length && text[i + 1] != CHAR_STAR && !text[i + 1].isWhitespace() -> {
                    val end = findClosingItalic(text, i + 1)
                    if (end > i + 1) {
                        withStyle(SpanStyle(fontStyle = FontStyle.Italic)) {
                            append(text.substring(i + 1, end))
                        }
                        i = end + 1
                    } else {
                        append(ch)
                        i++
                    }
                }
                else -> {
                    append(ch)
                    i++
                }
            }
        }
    }
}

/**
 * Safe Compose Markdown block renderer for chat messages and card text.
 * Supports headings (H1-H3), bold/italic/inline code, ordered & unordered lists,
 * blockquotes, horizontal rules, GFM tables, and fenced code blocks with Copy.
 */
@Composable
fun KitMarkdown(
    text: String,
    textColor: Color,
    metaColor: Color,
    modifier: Modifier = Modifier,
    bodySize: Float? = null,
    lineHeight: Float = RfMetrics.lineBubble
) {
    val theme = LocalRFTheme.current
    val size = bodySize ?: theme.size_mobile_body
    val blocks = remember(text) { parseKitMarkdown(text) }
    val codeBg = textColor.copy(alpha = RfMetrics.markdownInlineCodeAlpha)
    val bodyStyle = kitStyle(size, FontWeight.Normal, textColor, lineHeight)
        .copy(textDirection = TextDirection.Content, textAlign = TextAlign.Start)

    Column(modifier, verticalArrangement = Arrangement.spacedBy(dp(RfMetrics.markdownGap))) {
        blocks.forEach { block ->
            when (block) {
                is KitMarkdownBlock.Heading -> {
                    val headingSize = when (block.level) {
                        1 -> theme.size_title
                        2 -> theme.size_subheading
                        else -> size
                    }
                    val style = kitStyle(headingSize, FontWeight.SemiBold, textColor, RfMetrics.lineTitle)
                        .copy(textDirection = TextDirection.Content, textAlign = TextAlign.Start)
                    Text(formatMarkdownInline(block.text, codeBg), style = style, color = textColor)
                }
                is KitMarkdownBlock.Paragraph -> {
                    Text(formatMarkdownInline(block.text, codeBg), style = bodyStyle, color = textColor)
                }
                is KitMarkdownBlock.Quote -> {
                    Row(
                        Modifier.height(IntrinsicSize.Min),
                        horizontalArrangement = Arrangement.spacedBy(dp(RfMetrics.markdownQuoteGap))
                    ) {
                        Box(
                            Modifier
                                .width(dp(RfMetrics.replyAccentWidth))
                                .fillMaxHeight()
                                .clip(shapeOf(RfMetrics.replyRadius))
                                .background(metaColor)
                        )
                        Text(
                            formatMarkdownInline(block.text, codeBg),
                            style = bodyStyle.copy(color = metaColor),
                            color = metaColor
                        )
                    }
                }
                is KitMarkdownBlock.ListItem -> {
                    Row(
                        Modifier.padding(start = dp(RfMetrics.markdownListIndent)),
                        horizontalArrangement = Arrangement.spacedBy(dp(RfMetrics.markdownListGap)),
                        verticalAlignment = Alignment.Top
                    ) {
                        val markerText = block.marker ?: CHAR_BULLET.toString()
                        val markerStyle = if (block.marker != null) {
                            kitStyle(theme.size_secondary, FontWeight.Medium, metaColor, lineHeight, RfFonts.mono)
                                .copy(fontFeatureSettings = "tnum")
                        } else {
                            bodyStyle.copy(color = metaColor)
                        }
                        Text(markerText, style = markerStyle, color = metaColor)
                        Text(
                            formatMarkdownInline(block.text, codeBg),
                            modifier = Modifier.weight(1f, fill = false),
                            style = bodyStyle,
                            color = textColor
                        )
                    }
                }
                KitMarkdownBlock.HorizontalRule -> {
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .height(dp(RfMetrics.stroke))
                            .background(metaColor.copy(alpha = RfMetrics.disabledContent))
                    )
                }
                is KitMarkdownBlock.CodeBlock -> MarkdownCodeBlock(block)
                is KitMarkdownBlock.Table -> MarkdownTableBlock(block)
            }
        }
    }
}

@Composable
private fun MarkdownCodeBlock(block: KitMarkdownBlock.CodeBlock) {
    val theme = LocalRFTheme.current
    val context = LocalContext.current
    var copied by remember(block.code) { mutableStateOf(false) }
    LaunchedEffect(copied) {
        if (copied) {
            delay(COPIED_RESET_MS)
            copied = false
        }
    }
    val shape = shapeOf(theme.radius_md)
    val langLabel = block.language.ifEmpty { stringResource(R.string.kit_markdown_code) }
    val copyLabel = stringResource(if (copied) R.string.kit_markdown_copied else R.string.kit_markdown_copy)

    Column(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(theme.surface)
            .border(dp(RfMetrics.stroke), theme.line, shape)
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .background(theme.surface_white)
                .padding(horizontal = dp(RfMetrics.markdownCodePadH), vertical = dp(RfMetrics.markdownCodePadV)),
            verticalAlignment = Alignment.CenterVertically
        ) {
            KitText(
                untrustedDisplay(langLabel, UntrustedKind.Excerpt),
                style = kitStyle(theme.size_mobile_caption, FontWeight.Medium, theme.secondary, RfMetrics.lineTitle, RfFonts.mono)
            )
            Spacer(Modifier.weight(1f))
            Row(
                Modifier
                    .clip(shapeOf(theme.radius_sm))
                    .clickable(role = Role.Button) {
                        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        clipboard?.setPrimaryClip(ClipData.newPlainText(langLabel, block.code))
                        copied = true
                    }
                    .padding(horizontal = dp(RfMetrics.chipPadH), vertical = dp(RfMetrics.tagPadV)),
                horizontalArrangement = Arrangement.spacedBy(dp(RfMetrics.bubbleGap)),
                verticalAlignment = Alignment.CenterVertically
            ) {
                KitIcon(
                    if (copied) "check" else "copy",
                    RfMetrics.markdownCopyIcon,
                    if (copied) theme.success else theme.secondary
                )
                KitText(
                    copyLabel,
                    style = kitStyle(
                        theme.size_mobile_caption,
                        FontWeight.Medium,
                        if (copied) theme.success else theme.secondary,
                        RfMetrics.lineTitle
                    )
                )
            }
        }
        Box(Modifier.fillMaxWidth().height(dp(RfMetrics.stroke)).background(theme.line))
        Box(
            Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(dp(RfMetrics.markdownCodeBodyPad))
        ) {
            KitText(
                untrustedDisplay(block.code, UntrustedKind.Excerpt),
                style = kitStyle(theme.size_secondary, FontWeight.Normal, theme.text, RfMetrics.lineBody, RfFonts.mono)
                    .copy(textDirection = TextDirection.Ltr)
            )
        }
    }
}

@Composable
private fun MarkdownTableBlock(block: KitMarkdownBlock.Table) {
    val theme = LocalRFTheme.current
    val colCount = block.headers.size
    if (colCount == 0) return
    val shape = shapeOf(theme.radius_md)
    val density = LocalDensity.current
    val minColPx = with(density) { dp(RfMetrics.markdownColMin).roundToPx() }
    val maxColPx = with(density) { dp(RfMetrics.markdownColMax).roundToPx() }
    val dividerPx = with(density) { dp(RfMetrics.stroke).roundToPx() }.coerceAtLeast(1)
    val codeBg = theme.text.copy(alpha = RfMetrics.markdownInlineCodeAlpha)
    val headerStyle = kitStyle(theme.size_mobile_caption, FontWeight.SemiBold, theme.secondary, RfMetrics.lineTitle)
    val cellStyle = kitStyle(theme.size_secondary, FontWeight.Normal, theme.text, RfMetrics.lineSecondary)
    val rowCount = 1 + block.rows.size

    Box(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(theme.surface_white)
            .border(dp(RfMetrics.stroke), theme.line, shape)
            .horizontalScroll(rememberScrollState())
    ) {
        Layout(
            content = {
                // Header background
                Box(Modifier.background(theme.surface))
                // Row dividers (one after header, one between each body row)
                for (r in 0 until rowCount - 1) {
                    Box(Modifier.background(if (r == 0) theme.line else theme.line_soft))
                }
                // Header cells
                for (c in 0 until colCount) {
                    val align = block.aligns.getOrNull(c) ?: KitTableAlign.Start
                    Box(
                        Modifier.padding(horizontal = dp(RfMetrics.markdownCellPadH), vertical = dp(RfMetrics.markdownCellPadV)),
                        contentAlignment = tableAlignment(align)
                    ) {
                        Text(
                            formatMarkdownInline(block.headers[c], codeBg),
                            style = headerStyle.copy(textAlign = tableTextAlign(align)),
                            color = theme.secondary
                        )
                    }
                }
                // Body cells
                for (row in block.rows) {
                    for (c in 0 until colCount) {
                        val align = block.aligns.getOrNull(c) ?: KitTableAlign.Start
                        Box(
                            Modifier.padding(horizontal = dp(RfMetrics.markdownCellPadH), vertical = dp(RfMetrics.markdownCellPadV)),
                            contentAlignment = tableAlignment(align)
                        ) {
                            Text(
                                formatMarkdownInline(row.getOrNull(c).orEmpty(), codeBg),
                                style = cellStyle.copy(textAlign = tableTextAlign(align)),
                                color = theme.text
                            )
                        }
                    }
                }
            }
        ) { measurables, constraints ->
            val headerBgMeasurable = measurables[0]
            val dividerCount = (rowCount - 1).coerceAtLeast(0)
            val dividerMeasurables = measurables.subList(1, 1 + dividerCount)
            val cellMeasurables = measurables.subList(1 + dividerCount, measurables.size)

            val colWidths = IntArray(colCount) { minColPx }
            for (r in 0 until rowCount) {
                for (c in 0 until colCount) {
                    val m = cellMeasurables[r * colCount + c]
                    val intrinsic = m.maxIntrinsicWidth(Constraints.Infinity).coerceIn(minColPx, maxColPx)
                    if (intrinsic > colWidths[c]) colWidths[c] = intrinsic
                }
            }
            val totalWidth = colWidths.sum().coerceAtLeast(constraints.minWidth)
            val placedCells = ArrayList<androidx.compose.ui.layout.Placeable>(cellMeasurables.size)
            val rowHeights = IntArray(rowCount)
            for (r in 0 until rowCount) {
                var maxH = 0
                for (c in 0 until colCount) {
                    val p = cellMeasurables[r * colCount + c].measure(
                        Constraints(minWidth = colWidths[c], maxWidth = colWidths[c])
                    )
                    placedCells.add(p)
                    if (p.height > maxH) maxH = p.height
                }
                rowHeights[r] = maxH
            }
            val headerBg = headerBgMeasurable.measure(Constraints.fixed(totalWidth, rowHeights[0]))
            val dividers = dividerMeasurables.map { it.measure(Constraints.fixed(totalWidth, dividerPx)) }
            val totalHeight = rowHeights.sum() + dividerCount * dividerPx

            layout(totalWidth, totalHeight) {
                headerBg.placeRelative(0, 0)
                var y = 0
                for (r in 0 until rowCount) {
                    var x = 0
                    for (c in 0 until colCount) {
                        val p = placedCells[r * colCount + c]
                        p.placeRelative(x, y + (rowHeights[r] - p.height) / 2)
                        x += colWidths[c]
                    }
                    y += rowHeights[r]
                    if (r < dividerCount) {
                        dividers[r].placeRelative(0, y)
                        y += dividerPx
                    }
                }
            }
        }
    }
}

private fun tableAlignment(align: KitTableAlign): Alignment = when (align) {
    KitTableAlign.Center -> Alignment.Center
    KitTableAlign.End -> Alignment.CenterEnd
    KitTableAlign.Start -> Alignment.CenterStart
}

private fun tableTextAlign(align: KitTableAlign): TextAlign = when (align) {
    KitTableAlign.Center -> TextAlign.Center
    KitTableAlign.End -> TextAlign.End
    KitTableAlign.Start -> TextAlign.Start
}

private fun splitLines(text: String): List<String> {
    val normalized = if (text.indexOf(CHAR_CR) >= 0) text.replace(CHAR_CR.toString(), "") else text
    return normalized.split(CHAR_LF)
}

private fun isFenceLine(trimmed: String): Boolean = trimmed.length >= FENCE_LEN &&
    trimmed[0] == CHAR_BACKTICK &&
    trimmed[1] == CHAR_BACKTICK &&
    trimmed[2] == CHAR_BACKTICK

private fun isHorizontalRule(trimmed: String): Boolean {
    if (trimmed.length < FENCE_LEN) return false
    val first = trimmed[0]
    if (first != CHAR_DASH && first != CHAR_STAR && first != CHAR_UNDERSCORE) return false
    return trimmed.all { it == first }
}

private fun headingLevel(line: String): Int? {
    val trimmed = line.trimStart()
    var hashes = 0
    while (hashes < trimmed.length && hashes < MAX_HEADING_LEVEL && trimmed[hashes] == CHAR_HASH) {
        hashes++
    }
    if (hashes == 0 || hashes >= trimmed.length || trimmed[hashes] != CHAR_SPACE) return null
    return hashes
}

private fun isQuoteLine(line: String): Boolean {
    val trimmed = line.trimStart()
    return trimmed.startsWith(CHAR_GT) && (trimmed.length == 1 || trimmed[1] == CHAR_SPACE)
}

private fun unorderedListContent(trimmed: String): String? {
    if (trimmed.length < 2) return null
    val first = trimmed[0]
    if ((first == CHAR_DASH || first == CHAR_STAR || first == CHAR_PLUS) && trimmed[1] == CHAR_SPACE) {
        return trimmed.substring(2)
    }
    return null
}

private fun orderedListParts(trimmed: String): Pair<String, String>? {
    var i = 0
    while (i < trimmed.length && trimmed[i].isDigit()) i++
    if (i == 0 || i + 1 >= trimmed.length) return null
    if (trimmed[i] != CHAR_DOT || trimmed[i + 1] != CHAR_SPACE) return null
    return trimmed.substring(0, i + 1) to trimmed.substring(i + 2)
}

private fun splitTableRow(line: String): List<String> {
    var s = line.trim()
    if (s.startsWith(CHAR_PIPE)) s = s.substring(1)
    if (s.endsWith(CHAR_PIPE)) s = s.substring(0, s.length - 1)
    val cells = ArrayList<String>()
    val current = StringBuilder()
    var i = 0
    while (i < s.length) {
        val ch = s[i]
        if (ch == CHAR_BACKSLASH && i + 1 < s.length && s[i + 1] == CHAR_PIPE) {
            current.append(CHAR_PIPE)
            i += 2
        } else if (ch == CHAR_PIPE) {
            cells.add(current.toString().trim())
            current.clear()
            i++
        } else {
            current.append(ch)
            i++
        }
    }
    cells.add(current.toString().trim())
    return cells
}

private fun parseTableSeparator(line: String): List<KitTableAlign>? {
    val trimmed = line.trim()
    if (trimmed.indexOf(CHAR_PIPE) < 0 && trimmed.indexOf(CHAR_DASH) < 0) return null
    val cells = splitTableRow(trimmed)
    if (cells.isEmpty()) return null
    val aligns = ArrayList<KitTableAlign>(cells.size)
    for (cell in cells) {
        val startColon = cell.startsWith(CHAR_COLON)
        val endColon = cell.endsWith(CHAR_COLON)
        val dashes = cell.substring(if (startColon) 1 else 0, if (endColon && cell.length > 1) cell.length - 1 else cell.length)
        if (dashes.length < FENCE_LEN || !dashes.all { it == CHAR_DASH }) return null
        aligns.add(
            when {
                startColon && endColon -> KitTableAlign.Center
                endColon -> KitTableAlign.End
                else -> KitTableAlign.Start
            }
        )
    }
    return aligns
}

private fun hasInlineMarkdown(line: String): Boolean {
    var i = 0
    while (i < line.length) {
        val ch = line[i]
        if (ch == CHAR_BACKTICK) {
            val end = line.indexOf(CHAR_BACKTICK, i + 1)
            if (end > i + 1) return true
        } else if (ch == CHAR_STAR && i + 1 < line.length && line[i + 1] == CHAR_STAR) {
            val end = findDoubleStar(line, i + 2)
            if (end > i + 2) return true
        } else if (ch == CHAR_STAR && i + 1 < line.length && line[i + 1] != CHAR_STAR && !line[i + 1].isWhitespace()) {
            val end = findClosingItalic(line, i + 1)
            if (end > i + 1) return true
        }
        i++
    }
    return false
}

private fun findDoubleStar(text: String, start: Int): Int {
    var i = start
    while (i + 1 < text.length) {
        if (text[i] == CHAR_STAR && text[i + 1] == CHAR_STAR) return i
        i++
    }
    return -1
}

private fun findClosingItalic(text: String, start: Int): Int {
    var i = start
    while (i < text.length) {
        if (text[i] == CHAR_STAR && (i + 1 >= text.length || text[i + 1] != CHAR_STAR) && !text[i - 1].isWhitespace()) {
            return i
        }
        i++
    }
    return -1
}

private const val FENCE_LEN = 3
private const val MAX_HEADING_LEVEL = 6
private const val COPIED_RESET_MS = 1600L
private const val CHAR_LF = '\n'
private const val CHAR_CR = '\r'
private const val CHAR_SPACE = ' '
private const val CHAR_HASH = '#'
private const val CHAR_STAR = '*'
private const val CHAR_BACKTICK = '`'
private const val CHAR_PIPE = '|'
private const val CHAR_GT = '>'
private const val CHAR_DASH = '-'
private const val CHAR_UNDERSCORE = '_'
private const val CHAR_PLUS = '+'
private const val CHAR_DOT = '.'
private const val CHAR_COLON = ':'
private const val CHAR_BACKSLASH = '\\'
private const val CHAR_BULLET = '\u2022'
