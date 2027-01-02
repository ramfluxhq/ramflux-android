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
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text as semanticsText
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import org.ramflux.core.designsystem.R
import org.ramflux.designsystem.LocalRFTheme
import org.ramflux.designsystem.UntrustedKind
import org.ramflux.generated.RFTheme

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

/** Annotation tag attached to inline code spans so [KitMarkdown] draws rounded translucent pills behind them. */
const val INLINE_CODE_TAG = "rf-code"

/** Visual styling for inline code pills based on whether the host bubble is dark or light. */
data class InlineCodePillStyle(val pillFill: Color, val fontScale: Float)

/** Visual styling for fenced/multi-line code containers based on whether the host bubble is dark or light. */
data class CodeBlockPalette(
    val containerBg: Color,
    val headerBg: Color,
    val border: Color,
    val divider: Color,
    val codeInk: Color,
    val metaInk: Color
)

/** One visual line pill rect computed for an inline code span. */
internal data class InlineCodePillRect(val left: Float, val top: Float, val right: Float, val bottom: Float)

/** Returns translucent white pill styling on dark bubbles and warm neutral tint on light bubbles. */
fun inlineCodePillStyle(onDarkBubble: Boolean, theme: RFTheme): InlineCodePillStyle = InlineCodePillStyle(
    pillFill = if (onDarkBubble) {
        Color.White.copy(alpha = RfMetrics.markdownInlineCodeDarkAlpha)
    } else {
        theme.surface
    },
    fontScale = RfMetrics.markdownInlineCodeFontScale
)

/** Returns translucent white container styling on dark bubbles and warm neutral card styling on light bubbles. */
fun codeBlockPalette(onDarkBubble: Boolean, theme: RFTheme, textColor: Color, metaColor: Color): CodeBlockPalette = if (onDarkBubble) {
    CodeBlockPalette(
        containerBg = Color.White.copy(alpha = RfMetrics.markdownCodeBlockDarkBgAlpha),
        headerBg = Color.White.copy(alpha = RfMetrics.markdownCodeBlockDarkHeaderAlpha),
        border = Color.White.copy(alpha = RfMetrics.markdownCodeBlockDarkBorderAlpha),
        divider = Color.White.copy(alpha = RfMetrics.markdownCodeBlockDarkDividerAlpha),
        codeInk = textColor,
        metaInk = metaColor
    )
} else {
    CodeBlockPalette(
        containerBg = theme.surface,
        headerBg = theme.surface_white,
        border = theme.line,
        divider = theme.line,
        codeInk = theme.text,
        metaInk = theme.secondary
    )
}

/**
 * Computes per-line rounded background rects for an inline code span `[start, end)` inside [layoutResult].
 * Each line rect is inset vertically by [insetVPx] (clamped to keep vertical separation on wrapped lines)
 * and padded horizontally by [padHPx] within `[0, maxWidth]`, preventing jagged colliding slabs.
 */
internal fun computeInlineCodePillRects(
    layoutResult: TextLayoutResult,
    start: Int,
    end: Int,
    padHPx: Float,
    insetVPx: Float,
    maxWidth: Float
): List<InlineCodePillRect> {
    val text = layoutResult.layoutInput.text
    val safeStart = start.coerceAtLeast(0)
    val safeEnd = end.coerceAtMost(text.length)
    if (safeStart >= safeEnd) return emptyList()
    val startLine = layoutResult.getLineForOffset(safeStart)
    val endLine = layoutResult.getLineForOffset((safeEnd - 1).coerceAtLeast(safeStart))
    val rects = ArrayList<InlineCodePillRect>(endLine - startLine + 1)
    for (line in startLine..endLine) {
        val lineStart = maxOf(safeStart, layoutResult.getLineStart(line))
        val lineEnd = minOf(safeEnd, layoutResult.getLineEnd(line, visibleEnd = true))
        if (lineEnd <= lineStart) continue
        var minLeft = Float.POSITIVE_INFINITY
        var maxRight = Float.NEGATIVE_INFINITY
        for (offset in lineStart until lineEnd) {
            val ch = text[offset]
            if (ch == CHAR_LF || ch == CHAR_CR) continue
            val box = layoutResult.getBoundingBox(offset)
            if (box.right > box.left) {
                if (box.left < minLeft) minLeft = box.left
                if (box.right > maxRight) maxRight = box.right
            }
        }
        if (!minLeft.isFinite() || !maxRight.isFinite() || maxRight <= minLeft) continue
        val lineTop = layoutResult.getLineTop(line)
        val lineBottom = layoutResult.getLineBottom(line)
        val lineHeight = (lineBottom - lineTop).coerceAtLeast(0f)
        val effectiveInset = minOf(insetVPx, lineHeight * INLINE_CODE_MAX_INSET_FRACTION)
        val rectTop = lineTop + effectiveInset
        val rectBottom = (lineBottom - effectiveInset).coerceAtLeast(rectTop)
        val rectLeft = (minLeft - padHPx).coerceAtLeast(0f)
        val clampedMax = maxOf(maxWidth, maxRight)
        val rectRight = (maxRight + padHPx).coerceAtMost(clampedMax)
        if (rectRight > rectLeft && rectBottom > rectTop) {
            rects.add(InlineCodePillRect(rectLeft, rectTop, rectRight, rectBottom))
        }
    }
    return rects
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
        if (findMultilineBacktickEnd(lines, i) != null) return true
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
        val multilineCodeEnd = if (!isFenceLine(trimmed)) findMultilineBacktickEnd(lines, i) else null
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
            multilineCodeEnd != null -> {
                val codeLines = ArrayList<String>(multilineCodeEnd - i + 1)
                for (j in i..multilineCodeEnd) {
                    var part = lines[j]
                    if (j == i) {
                        val openIdx = part.indexOf(CHAR_BACKTICK)
                        part = part.substring(openIdx + 1)
                    }
                    if (j == multilineCodeEnd) {
                        val closeIdx = part.lastIndexOf(CHAR_BACKTICK)
                        if (closeIdx >= 0) part = part.substring(0, closeIdx)
                    }
                    codeLines.add(part)
                }
                blocks.add(KitMarkdownBlock.CodeBlock("", codeLines.joinToString(CHAR_LF.toString())))
                i = multilineCodeEnd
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
fun formatMarkdownInline(source: String, codeBackground: Color): AnnotatedString =
    formatMarkdownInline(source, codeBackground, TextUnit.Unspecified)

/**
 * Formats safe inline Markdown (**bold**, *italic*, `code`) over bidi-sanitized untrusted text,
 * tagging inline code spans with [INLINE_CODE_TAG] so [KitMarkdown] can paint rounded translucent pills.
 */
fun formatMarkdownInline(source: String, codeBackground: Color, codeFontSize: TextUnit): AnnotatedString {
    val text = untrustedDisplay(source, UntrustedKind.Excerpt)
    return buildAnnotatedString {
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            when {
                ch == CHAR_BACKTICK -> {
                    val end = text.indexOf(CHAR_BACKTICK, i + 1)
                    if (end > i + 1) {
                        pushStringAnnotation(INLINE_CODE_TAG, INLINE_CODE_TAG)
                        withStyle(
                            SpanStyle(
                                fontFamily = RfFonts.mono,
                                fontSize = codeFontSize,
                                background = codeBackground
                            )
                        ) {
                            append(text.substring(i + 1, end))
                        }
                        pop()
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
    lineHeight: Float = RfMetrics.lineBubble,
    onDarkBubble: Boolean = textColor.luminance() > DARK_TEXT_LUMINANCE
) {
    val theme = LocalRFTheme.current
    val size = bodySize ?: theme.size_mobile_body
    val blocks = remember(text) { parseKitMarkdown(text) }
    val pillStyle = inlineCodePillStyle(onDarkBubble, theme)
    val blockPalette = codeBlockPalette(onDarkBubble, theme, textColor, metaColor)
    val bodyStyle = kitStyle(size, FontWeight.Normal, textColor, lineHeight)
        .copy(textDirection = TextDirection.Content, textAlign = TextAlign.Start, lineBreak = BubbleLineBreak)
    val bodyInlineCodeStyle = kitStyle(size, FontWeight.Normal, textColor, maxOf(lineHeight, RfMetrics.lineBubbleInlineCode))
        .copy(textDirection = TextDirection.Content, textAlign = TextAlign.Start, lineBreak = BubbleLineBreak)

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
                        .copy(textDirection = TextDirection.Content, textAlign = TextAlign.Start, lineBreak = BubbleLineBreak)
                    MarkdownInlineText(
                        source = block.text,
                        style = style,
                        color = textColor,
                        pillStyle = pillStyle,
                        baseSizePx = headingSize
                    )
                }
                is KitMarkdownBlock.Paragraph -> {
                    MarkdownInlineText(
                        source = block.text,
                        style = bodyStyle,
                        inlineCodeStyle = bodyInlineCodeStyle,
                        color = textColor,
                        pillStyle = pillStyle,
                        baseSizePx = size
                    )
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
                        MarkdownInlineText(
                            source = block.text,
                            style = bodyStyle.copy(color = metaColor),
                            inlineCodeStyle = bodyInlineCodeStyle.copy(color = metaColor),
                            color = metaColor,
                            pillStyle = pillStyle,
                            baseSizePx = size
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
                        MarkdownInlineText(
                            source = block.text,
                            style = bodyStyle,
                            inlineCodeStyle = bodyInlineCodeStyle,
                            color = textColor,
                            pillStyle = pillStyle,
                            baseSizePx = size,
                            modifier = Modifier.weight(1f, fill = false)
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
                is KitMarkdownBlock.CodeBlock -> MarkdownCodeBlock(block, blockPalette)
                is KitMarkdownBlock.Table -> MarkdownTableBlock(block)
            }
        }
    }
}

@Composable
private fun MarkdownInlineText(
    source: String,
    style: TextStyle,
    color: Color,
    pillStyle: InlineCodePillStyle,
    baseSizePx: Float,
    modifier: Modifier = Modifier,
    inlineCodeStyle: TextStyle = style
) {
    val codeFontSize = (baseSizePx * pillStyle.fontScale).sp
    val semanticFormatted = remember(source, codeFontSize) {
        formatMarkdownInline(source, Color.Unspecified, codeFontSize)
    }
    val hasInlineCode = remember(semanticFormatted) {
        semanticFormatted.getStringAnnotations(INLINE_CODE_TAG, 0, semanticFormatted.length).isNotEmpty()
    }
    val shownFormatted = remember(source, codeFontSize, hasInlineCode) {
        if (hasInlineCode) {
            formatMarkdownInline(kitBreakableTokens(source), Color.Unspecified, codeFontSize)
        } else {
            semanticFormatted
        }
    }
    val codeRanges = remember(shownFormatted) {
        shownFormatted.getStringAnnotations(INLINE_CODE_TAG, 0, shownFormatted.length)
    }
    var layoutResult by remember(shownFormatted) { mutableStateOf<TextLayoutResult?>(null) }
    val density = LocalDensity.current
    val padHPx = with(density) { dp(RfMetrics.markdownInlineCodePadH).toPx() }
    val insetVPx = with(density) { dp(RfMetrics.markdownInlineCodeInsetV).toPx() }
    val radiusPx = with(density) { dp(RfMetrics.markdownInlineCodeRadius).toPx() }

    Text(
        text = shownFormatted,
        style = if (hasInlineCode) inlineCodeStyle else style,
        color = color,
        onTextLayout = { layoutResult = it },
        modifier = modifier
            .then(
                if (codeRanges.isNotEmpty()) {
                    Modifier.drawBehind {
                        val layout = layoutResult ?: return@drawBehind
                        val corner = CornerRadius(radiusPx, radiusPx)
                        codeRanges.forEach { range ->
                            val rects = computeInlineCodePillRects(
                                layoutResult = layout,
                                start = range.start,
                                end = range.end,
                                padHPx = padHPx,
                                insetVPx = insetVPx,
                                maxWidth = size.width
                            )
                            rects.forEach { rect ->
                                drawRoundRect(
                                    color = pillStyle.pillFill,
                                    topLeft = Offset(rect.left, rect.top),
                                    size = Size(rect.right - rect.left, rect.bottom - rect.top),
                                    cornerRadius = corner
                                )
                            }
                        }
                    }
                } else {
                    Modifier
                }
            )
            .semantics {
                if (hasInlineCode) {
                    semanticsText = semanticFormatted
                }
            }
    )
}

@Composable
private fun MarkdownCodeBlock(block: KitMarkdownBlock.CodeBlock, palette: CodeBlockPalette) {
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
            .background(palette.containerBg)
            .border(dp(RfMetrics.stroke), palette.border, shape)
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .background(palette.headerBg)
                .padding(horizontal = dp(RfMetrics.markdownCodePadH), vertical = dp(RfMetrics.markdownCodePadV)),
            verticalAlignment = Alignment.CenterVertically
        ) {
            KitText(
                untrustedDisplay(langLabel, UntrustedKind.Excerpt),
                style = kitStyle(theme.size_mobile_caption, FontWeight.Medium, palette.metaInk, RfMetrics.lineTitle, RfFonts.mono)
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
                    if (copied) theme.success else palette.metaInk
                )
                KitText(
                    copyLabel,
                    style = kitStyle(
                        theme.size_mobile_caption,
                        FontWeight.Medium,
                        if (copied) theme.success else palette.metaInk,
                        RfMetrics.lineTitle
                    )
                )
            }
        }
        Box(Modifier.fillMaxWidth().height(dp(RfMetrics.stroke)).background(palette.divider))
        Box(
            Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(dp(RfMetrics.markdownCodeBodyPad))
        ) {
            KitText(
                untrustedDisplay(block.code, UntrustedKind.Excerpt),
                style = kitStyle(theme.size_secondary, FontWeight.Normal, palette.codeInk, RfMetrics.lineBody, RfFonts.mono)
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

/**
 * Matches a multi-line single-backtick code block that starts on [startIndex] with a leading backtick
 * and closes on a later line with a trailing backtick.
 */
private fun findMultilineBacktickEnd(lines: List<String>, startIndex: Int): Int? {
    val first = lines[startIndex].trim()
    if (!first.startsWith(CHAR_BACKTICK) || isFenceLine(first)) return null
    if (first.indexOf(CHAR_BACKTICK, 1) >= 0) return null
    for (j in startIndex + 1 until lines.size) {
        val candidate = lines[j].trim()
        if (isFenceLine(candidate)) return null
        if (candidate.endsWith(CHAR_BACKTICK) && candidate.indexOf(CHAR_BACKTICK) == candidate.lastIndex) {
            return j
        }
        if (candidate.indexOf(CHAR_BACKTICK) >= 0) return null
    }
    return null
}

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
private const val DARK_TEXT_LUMINANCE = 0.5f
private const val INLINE_CODE_MAX_INSET_FRACTION = 0.22f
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
