// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.cards.renderer

import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import java.util.Locale
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import org.ramflux.designsystem.UntrustedKind
import org.ramflux.designsystem.kit.untrustedDisplay

/** Typed reads of one tree node's attributes. Missing or mistyped values read as null; nothing here throws. */
internal fun JsonObject.str(name: String): String? = (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.content

internal fun JsonObject.bool(name: String): Boolean? = (this[name] as? JsonPrimitive)?.booleanOrNull

internal fun JsonObject.num(name: String): Double? = (this[name] as? JsonPrimitive)?.takeUnless { it.isString }?.doubleOrNull

internal fun JsonObject.long(name: String): Long? = (this[name] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull

internal fun JsonObject.obj(name: String): JsonObject? = this[name] as? JsonObject

internal fun JsonObject.arr(name: String): JsonArray? = this[name] as? JsonArray

/** The first runtime-owned validation message of a node, if any (`errors` may hold strings or objects with a message). */
internal fun JsonObject.firstError(): String? {
    val first = arr("errors")?.firstOrNull() ?: return null
    return when (first) {
        is JsonPrimitive -> first.takeIf { it.isString }?.content
        is JsonObject -> first.str("message") ?: first.str("text")
        else -> null
    }?.let { trusted(it) }?.takeIf { it.isNotEmpty() }
}

/** Tree text is untrusted: it reaches the screen only through [untrustedDisplay], never as markup or links. */
internal fun trusted(value: String, kind: UntrustedKind = UntrustedKind.Excerpt): String = untrustedDisplay(value, kind)

/** The Locale the tree asks numbers, dates and plurals to use (CLDR tag from the runtime). */
internal fun formatLocale(tag: String?): Locale = tag?.takeIf { it.isNotEmpty() }?.let(Locale::forLanguageTag) ?: Locale.ENGLISH

/** Simple Markdown of Text nodes (spec 4.1): paragraphs, `- ` lists, **bold**, *italic* and `code`. No headings, images or links. */
internal fun markdownBlocks(source: String): List<Pair<Boolean, AnnotatedString>> {
    val out = ArrayList<Pair<Boolean, AnnotatedString>>()
    for (raw in source.split("\n")) {
        val line = raw.trimEnd()
        if (line.isBlank()) continue
        val bullet = line.trimStart().let { it.startsWith("- ") || it.startsWith("* ") }
        val text = if (bullet) line.trimStart().substring(2) else line
        out.add(bullet to inline(trusted(text)))
    }
    return out
}

private fun inline(text: String): AnnotatedString = buildAnnotatedString {
    var i = 0
    while (i < text.length) {
        when {
            text.startsWith("**", i) -> {
                val end = text.indexOf("**", i + 2)
                if (end > i + 2) {
                    withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) { append(text.substring(i + 2, end)) }
                    i = end + 2
                } else {
                    append(text[i])
                    i++
                }
            }
            text[i] == '`' -> {
                val end = text.indexOf('`', i + 1)
                if (end > i + 1) {
                    withStyle(SpanStyle(fontFamily = FontFamily.Monospace)) { append(text.substring(i + 1, end)) }
                    i = end + 1
                } else {
                    append(text[i])
                    i++
                }
            }
            text[i] == '*' && i + 1 < text.length && text[i + 1] != '*' -> {
                val end = text.indexOf('*', i + 1)
                if (end > i + 1) {
                    withStyle(SpanStyle(fontStyle = FontStyle.Italic)) { append(text.substring(i + 1, end)) }
                    i = end + 1
                } else {
                    append(text[i])
                    i++
                }
            }
            else -> {
                append(text[i])
                i++
            }
        }
    }
}

/** Renders a number value with the tree's format locale: `value / scale` with an optional unit. */
internal fun formatNumber(value: Double, scale: Double, locale: Locale, unit: String?): String {
    val divisor = if (scale == 0.0) 1.0 else scale
    val formatted = java.text.NumberFormat.getNumberInstance(locale).apply { maximumFractionDigits = 3 }.format(value / divisor)
    return if (unit.isNullOrEmpty()) formatted else "$formatted $unit"
}

/** Computes a clean 4-step upper bound for a positive Y-axis (matching PRX A2UiCharts). */
internal fun niceAxisUpper(rawMax: Double): Double {
    if (!rawMax.isFinite() || rawMax <= 0.0) return 1.0
    val roughStep = rawMax / 4.0
    val pow = Math.pow(10.0, kotlin.math.floor(kotlin.math.log10(roughStep)))
    val frac = roughStep / pow
    val niceFrac = when {
        frac <= 1.0 -> 1.0
        frac <= 2.0 -> 2.0
        frac <= 2.5 -> 2.5
        frac <= 5.0 -> 5.0
        else -> 10.0
    }
    return niceFrac * pow * 4.0
}

/** Computes padded (min, max) Y-axis bounds from scaled series values. */
internal fun chartAxisBounds(values: List<Double>): Pair<Double, Double> {
    var maxVal = 0.0
    var minVal = 0.0
    for (v in values) {
        if (!v.isFinite()) continue
        if (v > maxVal) maxVal = v
        if (v < minVal) minVal = v
    }
    if (maxVal == minVal) maxVal = minVal + 1.0
    if (minVal >= 0.0) {
        val upper = niceAxisUpper(maxVal * 1.08)
        return 0.0 to if (upper > 0.0) upper else 1.0
    }
    val range = maxVal - minVal
    val paddedMax = maxVal + range * 0.12
    val paddedMin = minVal - range * 0.1
    return paddedMin to if (paddedMax > paddedMin) paddedMax else paddedMin + 1.0
}

/** Compact K/M axis tick formatter (matching PRX A2UiCharts). */
internal fun formatAxisNumber(value: Double): String {
    if (!value.isFinite()) return "0"
    val abs = kotlin.math.abs(value)
    return when {
        abs >= 1_000_000.0 -> "${String.format(Locale.US, "%.1f", value / 1_000_000.0).removeSuffix(".0")}M"
        abs >= 1_000.0 -> "${String.format(Locale.US, "%.1f", value / 1_000.0).removeSuffix(".0")}K"
        value % 1.0 == 0.0 -> value.toLong().toString()
        else -> String.format(Locale.US, "%.1f", value).removeSuffix(".0")
    }
}

/** Encodes table columns and stringified rows as RFC-4180 CSV. */
internal fun tableToCsv(headers: List<String>, rows: List<List<String>>): String {
    fun escape(cell: String): String {
        val needsQuotes = cell.any { it == ',' || it == '"' || it == '\n' || it == '\r' }
        return if (needsQuotes) "\"${cell.replace("\"", "\"\"")}\"" else cell
    }
    val lines = ArrayList<String>(rows.size + 1)
    lines.add(headers.joinToString(",") { escape(it) })
    for (row in rows) {
        lines.add(headers.indices.joinToString(",") { idx -> escape(row.getOrNull(idx).orEmpty()) })
    }
    return lines.joinToString("\n")
}

/** Compares two table cells numerically when both parse as finite numbers, otherwise case-insensitively. */
internal fun compareTableCells(a: JsonPrimitive?, b: JsonPrimitive?, locale: Locale): Int {
    val numA = a?.takeUnless { it.isString }?.doubleOrNull ?: a?.content?.trim()?.toDoubleOrNull()
    val numB = b?.takeUnless { it.isString }?.doubleOrNull ?: b?.content?.trim()?.toDoubleOrNull()
    if (numA != null && numB != null && numA.isFinite() && numB.isFinite()) {
        return numA.compareTo(numB)
    }
    val strA = a?.content.orEmpty()
    val strB = b?.content.orEmpty()
    return strA.lowercase(locale).compareTo(strB.lowercase(locale))
}

/** Resolves a chart series tone (`1..6`) to a 1-based palette slot, falling back to `1 + idx % 6`. */
internal fun chartToneSlot(tone: Int?, fallbackIndex: Int): Int =
    if (tone != null && tone in 1..CHART_PALETTE_SIZE) tone else 1 + Math.floorMod(fallbackIndex, CHART_PALETTE_SIZE)

internal const val CHART_PALETTE_SIZE = 6

/** Resolved geometry and percentage for one pie/donut chart slice. */
internal data class PieSliceMetric(
    val index: Int,
    val label: String,
    val value: Double,
    val share: Double,
    val percent: Double,
    val startAngle: Float,
    val sweepAngle: Float
)

/** Computes pie/donut slice angles (starting at 12 o'clock / -90 deg) and percentages from non-negative values. */
internal fun pieSliceMetrics(points: List<JsonObject>): List<PieSliceMetric> {
    val values = points.map { (it.num("value") ?: 0.0).takeIf { v -> v.isFinite() && v > 0.0 } ?: 0.0 }
    val total = values.sum()
    var cursor = -90f
    return points.mapIndexed { idx, point ->
        val value = values[idx]
        val share = if (total > 0.0) value / total else 0.0
        val sweep = (share * 360.0).toFloat()
        val metric = PieSliceMetric(
            index = idx,
            label = trusted(point.str("label").orEmpty()),
            value = value,
            share = share,
            percent = share * 100.0,
            startAngle = cursor,
            sweepAngle = sweep
        )
        cursor += sweep
        metric
    }
}

/** Hit-tests a point relative to the pie/donut center and returns the touched slice index, or null outside the ring. */
internal fun pieSliceIndexAt(dx: Float, dy: Float, outerRadius: Float, innerRadius: Float, slices: List<PieSliceMetric>): Int? {
    val dist = kotlin.math.hypot(dx.toDouble(), dy.toDouble()).toFloat()
    if (dist > outerRadius || dist < innerRadius) return null
    val deg = Math.toDegrees(kotlin.math.atan2(dy.toDouble(), dx.toDouble())).toFloat()
    // Normalize relative to -90 degrees (12 o'clock) into [0, 360).
    val fromTop = ((deg + 90f) % 360f + 360f) % 360f
    var elapsed = 0f
    for (slice in slices) {
        if (slice.sweepAngle <= 0f) continue
        val next = elapsed + slice.sweepAngle
        if (fromTop >= elapsed && fromTop <= next) return slice.index
        elapsed = next
    }
    return slices.lastOrNull { it.sweepAngle > 0f }?.index
}

/** Horizontal alignment for table columns and cells (`columns[].align`). */
internal enum class TableColumnAlign { Start, Center, End }

/** Resolves an optional `columns[].align` (`start`, `center`, `end`), falling back to numeric right-align or start. */
internal fun resolveTableAlign(align: String?, numeric: Boolean): TableColumnAlign = when (align) {
    "start" -> TableColumnAlign.Start
    "center" -> TableColumnAlign.Center
    "end" -> TableColumnAlign.End
    else -> if (numeric) TableColumnAlign.End else TableColumnAlign.Start
}
