// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.designsystem.kit

import android.graphics.Paint
import android.graphics.Typeface
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFontFamilyResolver
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.sp
import androidx.core.graphics.withSave
import org.ramflux.designsystem.Bidi
import org.ramflux.designsystem.LocalRFTheme
import org.ramflux.designsystem.UntrustedKind

/**
 * Codes users compare: safety numbers, fingerprints, pairing codes, the six-digit code, device ids, recovery
 * words and URLs. Always left-to-right in the bundled mono face with ASCII digits taken from the raw value,
 * never from a number formatter. Groups keep their order in every layout direction and wrap left to right;
 * each group is its own accessibility node, and digit groups are read digit by digit.
 *
 * Groups come from whitespace in [value], or from fixed runs of [groupSize] characters when it is above
 * zero. [numbered] prefixes each group with its 1-based position, for recovery phrases.
 */
@Composable
fun LtrCode(
    value: String,
    modifier: Modifier = Modifier,
    groupSize: Int = 0,
    numbered: Boolean = false,
    size: Float? = null,
    weight: FontWeight = FontWeight.Normal,
    tracking: Float = 0f,
    line: Float = RfMetrics.lineBody,
    centered: Boolean = false,
    tag: String? = null
) {
    val theme = LocalRFTheme.current
    val textSize = size ?: theme.size_body
    val groups = ltrCodeGroups(value, groupSize, numbered)
    val style = kitStyle(textSize, weight, theme.text, line, RfFonts.mono, tracking)
        .copy(textDirection = TextDirection.Ltr)
    // One mono space plus the tracking, so grouped codes keep the spacing of the joined string.
    val gap = with(LocalDensity.current) { (textSize * MONO_ADVANCE + tracking).sp.toDp() }
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        FlowRow(
            modifier.kitTag(tag),
            horizontalArrangement = Arrangement.spacedBy(gap, if (centered) Alignment.CenterHorizontally else Alignment.Start),
            itemVerticalAlignment = Alignment.CenterVertically
        ) {
            groups.forEach { group ->
                val spoken = if (group.all { it.isDigit() }) group.toList().joinToString(SPACE.toString()) else null
                KitText(group, Modifier.semantics { if (spoken != null) contentDescription = spoken }, style = style)
            }
        }
    }
}

/**
 * Secret words that must never become a String, such as the one-time recovery phrase: the [LtrCode] rules
 * (left to right in every locale, the mono face, numbered words in reading order, text size from the font
 * scale) applied to borrowed character arrays. [draw] lends word `index`'s characters only while a frame
 * is drawn; nothing is copied, laid out as a String or exposed to accessibility, so the owner's
 * show-once and erasure guarantees hold. Numbers are ASCII. The columns follow the available width;
 * a word longer than a column is narrowed to fit instead of overlapping its neighbour.
 */
@Composable
fun LtrSecretWords(count: Int, draw: (Int, (CharArray) -> Unit) -> Unit, modifier: Modifier = Modifier, tag: String? = null) {
    val theme = LocalRFTheme.current
    val density = LocalDensity.current
    val typeface = LocalFontFamilyResolver.current.resolve(RfFonts.mono).value as? Typeface ?: Typeface.MONOSPACE
    val color = theme.text.toArgb()
    val textPx = with(density) { theme.size_body.sp.toPx() }
    val paint = remember(typeface, textPx, color) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.typeface = typeface
            textSize = textPx
            this.color = color
        }
    }
    val numberStyle = kitStyle(theme.size_body, FontWeight.Normal, theme.secondary, RfMetrics.lineBody, RfFonts.mono)
    val gap = dp(RfMetrics.secretGap)
    val line = with(density) { (theme.size_body * RfMetrics.lineBody).sp.toDp() }
    val numberWidth = with(density) { (textPx * MONO_ADVANCE * (count.toString().length + 1)).toDp() }
    val wordWidth = with(density) { (textPx * MONO_ADVANCE * SECRET_WORD_CHARS).toDp() }
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        BoxWithConstraints(modifier.fillMaxWidth().kitTag(tag)) {
            val columns = (maxWidth / (numberWidth + wordWidth + gap)).toInt().coerceAtLeast(1)
            Column(verticalArrangement = Arrangement.spacedBy(gap)) {
                for (row in 0 until (count + columns - 1) / columns) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(gap)) {
                        for (column in 0 until columns) {
                            val index = row * columns + column
                            Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                                if (index < count) {
                                    KitText((index + 1).toString(), Modifier.width(numberWidth), style = numberStyle)
                                    SecretWord(index, draw, paint, Modifier.weight(1f).height(line).kitTag(tag?.let { "$it-$index" }))
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * Receives each secret word as it is drawn. Only the opt-in real-run test build provides one (the app's
 * `RealRunProbe`, same process as its instrumentation); every other build leaves it null, so the words reach
 * nothing but the canvas. The probe must copy into erasable storage and never log.
 */
fun interface SecretWordsProbe {
    fun seen(index: Int, chars: CharArray)
}

val LocalSecretWordsProbe = androidx.compose.runtime.staticCompositionLocalOf<SecretWordsProbe?> { null }

@Composable
private fun SecretWord(index: Int, draw: (Int, (CharArray) -> Unit) -> Unit, paint: Paint, modifier: Modifier) {
    val probe = LocalSecretWordsProbe.current
    Canvas(modifier) {
        val metrics = paint.fontMetrics
        val baseline = size.height / 2f - (metrics.ascent + metrics.descent) / 2f
        draw(index) { chars ->
            probe?.seen(index, chars)
            val width = paint.measureText(chars, 0, chars.size)
            val canvas = drawContext.canvas.nativeCanvas
            canvas.withSave {
                if (width > size.width && width > 0f) canvas.scale(size.width / width, 1f)
                canvas.drawText(chars, 0, chars.size, 0f, baseline, paint)
            }
        }
    }
}

/**
 * imToken-style 2-column × 12-row numbered (`01`..`24`) recovery-phrase card grid.
 * When [revealed] is false, renders crisp privacy-veiled bars without borrowing the words;
 * when [revealed] is true, draws borrowed [CharArray] words directly onto the canvas (zero Strings).
 */
@Composable
fun LtrSecretWordGrid(
    count: Int,
    revealed: Boolean,
    draw: (Int, (CharArray) -> Unit) -> Unit,
    modifier: Modifier = Modifier,
    tag: String? = null
) {
    val theme = LocalRFTheme.current
    val density = LocalDensity.current
    val typeface = LocalFontFamilyResolver.current.resolve(RfFonts.mono).value as? Typeface ?: Typeface.MONOSPACE
    val color = theme.text.toArgb()
    val textPx = with(density) { theme.size_body.sp.toPx() }
    val paint = remember(typeface, textPx, color) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.typeface = typeface
            textSize = textPx
            this.color = color
        }
    }
    val numberStyle = kitStyle(theme.size_secondary, FontWeight.Medium, theme.secondary, RfMetrics.lineBody, RfFonts.mono)
    val gap = dp(RfMetrics.secretGap)
    val line = with(density) { (theme.size_body * RfMetrics.lineBody).sp.toDp() }
    val cardShape = RoundedCornerShape(dp(theme.radius_card))
    val maskShape = RoundedCornerShape(dp(RfMetrics.homeRadius))
    val rows = (count + 1) / 2
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        Column(modifier.fillMaxWidth().kitTag(tag), verticalArrangement = Arrangement.spacedBy(gap)) {
            for (row in 0 until rows) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(gap)) {
                    for (column in 0 until 2) {
                        val index = row * 2 + column
                        if (index < count) {
                            val cellTag = tag?.let { "$it-$index" }
                            Row(
                                Modifier.weight(1f)
                                    .heightIn(min = dp(RfMetrics.hit))
                                    .clip(cardShape)
                                    .background(theme.surface)
                                    .border(dp(RfMetrics.stroke), theme.line, cardShape)
                                    .padding(horizontal = dp(RfMetrics.fieldPad), vertical = dp(RfMetrics.fieldPadV))
                                    .kitTag(cellTag),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(gap)
                            ) {
                                KitText((index + 1).toString().padStart(2, '0'), style = numberStyle)
                                if (revealed) {
                                    SecretWord(index, draw, paint, Modifier.weight(1f).height(line))
                                } else {
                                    Box(
                                        Modifier.weight(1f)
                                            .height(dp(RfMetrics.codeDot))
                                            .clip(maskShape)
                                            .background(theme.line_strong)
                                    )
                                }
                            }
                        } else {
                            Spacer(Modifier.weight(1f))
                        }
                    }
                }
            }
        }
    }
}

/**
 * Tappable word chip for imToken-style recovery phrase verification. Draws the borrowed [CharArray]
 * centered on Canvas (never converting to a String) with a minimum 48 dp touch target.
 */
@Composable
fun LtrSecretWordChip(
    index: Int,
    selected: Boolean,
    enabled: Boolean,
    draw: (Int, (CharArray) -> Unit) -> Unit,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    accessibilityLabel: String? = null,
    tag: String? = null
) {
    val theme = LocalRFTheme.current
    val density = LocalDensity.current
    val typeface = LocalFontFamilyResolver.current.resolve(RfFonts.mono).value as? Typeface ?: Typeface.MONOSPACE
    val ink = if (selected) theme.primary else theme.text
    val textPx = with(density) { theme.size_body.sp.toPx() }
    val paint = remember(typeface, textPx, ink) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.typeface = typeface
            textSize = textPx
            color = ink.toArgb()
        }
    }
    val shape = RoundedCornerShape(dp(theme.radius_card))
    val background = if (selected) theme.primary.copy(alpha = RfMetrics.disabledContainer) else theme.surface
    val borderColor = if (selected) theme.primary else theme.line
    val borderWidth = dp(if (selected) RfMetrics.controlStroke else RfMetrics.stroke)
    val line = with(density) { (theme.size_body * RfMetrics.lineBody).sp.toDp() }
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        Box(
            modifier
                .heightIn(min = dp(RfMetrics.hit))
                .clip(shape)
                .background(background)
                .border(borderWidth, borderColor, shape)
                .alpha(if (enabled) 1f else RfMetrics.disabledAlpha)
                .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
                .semantics {
                    this.selected = selected
                    if (accessibilityLabel != null) contentDescription = accessibilityLabel
                }
                .padding(horizontal = dp(RfMetrics.secretGap), vertical = dp(RfMetrics.fieldPadV))
                .kitTag(tag),
            contentAlignment = Alignment.Center
        ) {
            CenteredSecretWord(index, draw, paint, Modifier.fillMaxWidth().height(line))
        }
    }
}

/** Draws a single borrowed secret word inside a filled challenge target slot, without creating a String. */
@Composable
fun LtrSecretSlotWord(index: Int, draw: (Int, (CharArray) -> Unit) -> Unit, modifier: Modifier = Modifier, error: Boolean = false) {
    val theme = LocalRFTheme.current
    val density = LocalDensity.current
    val typeface = LocalFontFamilyResolver.current.resolve(RfFonts.mono).value as? Typeface ?: Typeface.MONOSPACE
    val ink = if (error) theme.danger else theme.text
    val textPx = with(density) { theme.size_body.sp.toPx() }
    val paint = remember(typeface, textPx, ink) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.typeface = typeface
            textSize = textPx
            color = ink.toArgb()
        }
    }
    val line = with(density) { (theme.size_body * RfMetrics.lineBody).sp.toDp() }
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        CenteredSecretWord(index, draw, paint, modifier.fillMaxWidth().height(line))
    }
}

@Composable
private fun CenteredSecretWord(index: Int, draw: (Int, (CharArray) -> Unit) -> Unit, paint: Paint, modifier: Modifier) {
    Canvas(modifier) {
        val metrics = paint.fontMetrics
        val baseline = size.height / 2f - (metrics.ascent + metrics.descent) / 2f
        draw(index) { chars ->
            val width = paint.measureText(chars, 0, chars.size)
            val canvas = drawContext.canvas.nativeCanvas
            canvas.withSave {
                if (width > size.width && width > 0f) {
                    canvas.scale(size.width / width, 1f)
                    canvas.drawText(chars, 0, chars.size, 0f, baseline, paint)
                } else {
                    val left = ((size.width - width) / 2f).coerceAtLeast(0f)
                    canvas.drawText(chars, 0, chars.size, left, baseline, paint)
                }
            }
        }
    }
}

/** The display groups of a code, with ASCII digits and no bidirectional controls. */
fun ltrCodeGroups(value: String, groupSize: Int = 0, numbered: Boolean = false): List<String> {
    val clean = Bidi.code(value)
    val groups = if (groupSize > 0) {
        clean.filterNot { it.isWhitespace() }.chunked(groupSize)
    } else {
        words(clean)
    }
    return if (numbered) groups.mapIndexed { index, group -> (index + 1).toString() + SPACE + group } else groups
}

private fun words(value: String): List<String> {
    val result = mutableListOf<String>()
    val current = StringBuilder()
    value.forEach { char ->
        if (char.isWhitespace()) {
            if (current.isNotEmpty()) result += current.toString()
            current.clear()
        } else {
            current.append(char)
        }
    }
    if (current.isNotEmpty()) result += current.toString()
    return result
}

/**
 * Peer-supplied text: display names, group names, file names and message excerpts. The text is neutralised
 * by [Bidi.sanitize] and laid out as its own paragraph with first-strong direction, so it can neither
 * reorder neighbouring host text nor disguise a file extension. [style] defaults to the kit body text.
 */
@Composable
fun UntrustedText(
    value: String,
    modifier: Modifier = Modifier,
    kind: UntrustedKind = UntrustedKind.Name,
    style: TextStyle? = null,
    maxLines: Int = Int.MAX_VALUE,
    overflow: TextOverflow = TextOverflow.Ellipsis
) {
    val theme = LocalRFTheme.current
    val base = style ?: kitStyle(theme.size_mobile_body, FontWeight.Normal, theme.text, RfMetrics.lineBody)
    KitText(
        untrustedDisplay(value, kind),
        modifier,
        style = base.copy(textDirection = TextDirection.Content),
        maxLines = maxLines,
        overflow = overflow
    )
}

/** What [UntrustedText] shows for [value]. */
fun untrustedDisplay(value: String, kind: UntrustedKind): String =
    if (kind == UntrustedKind.FileName) Bidi.fileName(value) else Bidi.sanitize(value, kind)

private const val MONO_ADVANCE = 0.6f

// Room for the longest common recovery word (eight letters) plus a space.
private const val SECRET_WORD_CHARS = 9
private const val SPACE = ' '
