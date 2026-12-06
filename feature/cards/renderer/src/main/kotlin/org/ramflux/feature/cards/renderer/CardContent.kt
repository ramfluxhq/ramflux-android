// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Span Brain

package org.ramflux.feature.cards.renderer

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.graphics.vector.toPath
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import java.util.Locale
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.ramflux.data.cards.CardNode
import org.ramflux.designsystem.LocalRFTheme
import org.ramflux.designsystem.kit.KitButton
import org.ramflux.designsystem.kit.KitButtonKind
import org.ramflux.designsystem.kit.KitIcon
import org.ramflux.designsystem.kit.KitMarkdown
import org.ramflux.designsystem.kit.KitMeta
import org.ramflux.designsystem.kit.KitSearchField
import org.ramflux.designsystem.kit.KitText
import org.ramflux.designsystem.kit.kitStyle
import org.ramflux.designsystem.kit.shapeOf

/** Text (spec 4.1): `body` or `caption`, Markdown block/inline rendering, nothing for an empty string. */
@Composable
internal fun CardText(node: CardNode, ctx: CardContext) {
    val theme = LocalRFTheme.current
    val text = node.attrs.str("text").orEmpty()
    if (text.isEmpty()) return
    val caption = node.attrs.str("variant") == "caption"
    val color = if (caption) theme.secondary else theme.text
    KitMarkdown(
        text = text,
        textColor = color,
        metaColor = theme.secondary,
        modifier = Modifier.fillMaxWidth(),
        bodySize = if (caption) theme.size_secondary else theme.size_body,
        lineHeight = 1.448f
    )
}

/** Icon (spec 4.2): a named icon from the design kit, or bounded path data drawn in a 24 viewBox. Never an SVG document. */
@Composable
internal fun CardIcon(node: CardNode, ctx: CardContext) {
    val theme = LocalRFTheme.current
    val name = node.attrs.str("name")
    val path = node.attrs.str("path") ?: node.attrs.str("svgPath")
    val label = node.attrs.str("label")
    when {
        name != null -> KitIcon(name, ICON_SIZE, theme.text, description = label)
        path != null -> {
            // Untrusted path data: a malformed path draws the empty box, never a crash.
            val parsed = remember(path) { runCatching { PathParser().parsePathString(path).toNodes().toPath() }.getOrNull() }
            if (parsed == null) {
                Box(Modifier.size(ICON_SIZE.dp))
            } else {
                Canvas(Modifier.size(ICON_SIZE.dp)) {
                    val factor = size.width / PATH_VIEWBOX
                    scale(factor, factor, pivot = Offset.Zero) { drawPath(parsed, theme.text) }
                }
            }
        }
        else -> Box(Modifier.size(ICON_SIZE.dp))
    }
}

/**
 * Image (spec 4.15): the bytes come through the object API for a core `attachment` selector (see [rememberCardImage]); the box
 * shows a placeholder while they load and "Image unavailable" on any failure. No URL is ever loaded. Tap opens the full view.
 */
@Composable
internal fun CardImage(node: CardNode, ctx: CardContext) {
    val theme = LocalRFTheme.current
    val variant = node.attrs.str("variant") ?: "mediumFeature"
    val description = node.attrs.str("description").orEmpty()
    val shape = shapeOf(theme.radius_md)
    val box = when (variant) {
        "icon" -> Modifier.size(24.dp)
        "avatar" -> Modifier.size(40.dp).background(theme.surface, CircleShape)
        "smallFeature" -> Modifier.size(96.dp)
        "largeFeature" -> Modifier.fillMaxWidth().aspectRatio(4f / 3f).heightIn(max = 420.dp)
        "header" -> Modifier.fillMaxWidth().aspectRatio(2f).heightIn(max = 240.dp)
        else -> Modifier.fillMaxWidth().aspectRatio(16f / 9f).heightIn(max = 280.dp)
    }
    val load by rememberCardImage(ctx.input.ref, node, ctx.tree)
    val semantic = if (description.isEmpty()) Modifier else Modifier.semantics { contentDescription = description }
    val clip = if (variant == "avatar") CircleShape else shape
    Box(
        box
            .background(theme.surface, clip)
            .clip(clip)
            .then(semantic),
        contentAlignment = Alignment.Center
    ) {
        ImageBox(load, node.attrs.str("fit"), description, showLabel = variant != "icon" && variant != "avatar")
    }
}

/** Chart (spec 4.18): line or bar, one or two series, Y-axis ticks, tap/drag readout, and table toggle. */
@Composable
internal fun CardChart(node: CardNode, ctx: CardContext) {
    val theme = LocalRFTheme.current
    val kind = node.attrs.str("kind") ?: "line"
    val scale = node.attrs.num("scale") ?: 1.0
    val unit = node.attrs.str("unit")?.let { trusted(it) }
    val series = node.attrs.arr("series")?.mapNotNull { it as? JsonObject }.orEmpty()
    val data = series.map { s -> s.arr("points")?.mapNotNull { it as? JsonObject }.orEmpty() }
    var table by rememberSaveable(node.key) { mutableStateOf(false) }
    var selectedIndex by rememberSaveable(node.key) { mutableStateOf<Int?>(null) }
    val locale = ctx.format
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                KitText(
                    trusted(node.attrs.str("title").orEmpty()),
                    style = kitStyle(theme.size_subheading, FontWeight.SemiBold, theme.text, 1.448f)
                )
                unit?.let { KitMeta(it) }
            }
            KitButton(
                label = stringResource(if (table) R.string.card_chart_show_chart else R.string.card_chart_show_table),
                onClick = { table = !table },
                kind = KitButtonKind.Text
            )
        }
        val hasData = data.any { it.isNotEmpty() }
        if (!hasData) {
            Box(Modifier.fillMaxWidth().height(140.dp), contentAlignment = Alignment.Center) {
                KitMeta(stringResource(R.string.card_no_data), centered = true)
            }
        } else if (table) {
            ChartTable(series, data, scale, unit, locale)
        } else {
            val activeIdx = selectedIndex?.takeIf { idx -> data.any { idx in it.indices } }
            if (activeIdx != null) {
                ChartReadoutStrip(activeIdx, series, data, scale, unit, locale)
            } else {
                ChartLegend(series, data, scale, unit, locale)
            }
            ChartPlot(
                kind = kind,
                data = data,
                scale = scale,
                selectedIndex = activeIdx,
                onSelectIndex = { selectedIndex = it },
                first = theme.chart_1,
                second = theme.chart_2,
                grid = theme.line,
                base = theme.line_strong,
                axisText = theme.secondary,
                surfaceFill = theme.surface_white
            )
            XLabels(data.firstOrNull().orEmpty())
        }
    }
}

@Composable
private fun ChartReadoutStrip(
    index: Int,
    series: List<JsonObject>,
    data: List<List<JsonObject>>,
    scale: Double,
    unit: String?,
    locale: Locale
) {
    val theme = LocalRFTheme.current
    val xLabel = trusted(data.firstOrNull()?.getOrNull(index)?.str("label").orEmpty())
    val tabularMono = kitStyle(theme.size_meta, FontWeight.SemiBold, theme.text, 1.3f, FontFamily.Monospace)
        .copy(fontFeatureSettings = "tnum")
    FlowRow(
        Modifier
            .clip(shapeOf(theme.radius_chip))
            .background(theme.surface)
            .border(1.dp, theme.line, shapeOf(theme.radius_chip))
            .padding(horizontal = 10.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        if (xLabel.isNotEmpty()) {
            KitText(xLabel, style = kitStyle(theme.size_meta, FontWeight.SemiBold, theme.text, 1.3f))
        }
        series.forEachIndexed { sIdx, s ->
            val v = data.getOrNull(sIdx)?.getOrNull(index)?.num("value") ?: return@forEachIndexed
            val color = if (sIdx == 0) theme.chart_1 else theme.chart_2
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                Box(Modifier.size(7.dp).background(color, CircleShape))
                if (series.size > 1) {
                    val name = trusted(s.str("label").orEmpty())
                    if (name.isNotEmpty()) {
                        KitMeta(name)
                    }
                }
                KitText(formatNumber(v, scale, locale, unit), style = tabularMono)
            }
        }
    }
}

@Composable
private fun ChartLegend(series: List<JsonObject>, data: List<List<JsonObject>>, scale: Double, unit: String?, locale: Locale) {
    val theme = LocalRFTheme.current
    val tabularMeta = kitStyle(theme.size_meta, FontWeight.Normal, theme.secondary, 1.3f)
        .copy(fontFeatureSettings = "tnum")
    FlowRow(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        series.forEachIndexed { index, s ->
            val color = if (index == 0) theme.chart_1 else theme.chart_2
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(8.dp).background(color, CircleShape))
                Spacer(Modifier.width(7.dp))
                KitMeta(trusted(s.str("label").orEmpty()))
                val last = data.getOrNull(index)?.lastOrNull()?.num("value")
                if (last != null) {
                    Spacer(Modifier.width(6.dp))
                    KitText(formatNumber(last, scale, locale, unit), style = tabularMeta)
                }
            }
        }
    }
}

@Composable
private fun ChartPlot(
    kind: String,
    data: List<List<JsonObject>>,
    scale: Double,
    selectedIndex: Int?,
    onSelectIndex: (Int?) -> Unit,
    first: Color,
    second: Color,
    grid: Color,
    base: Color,
    axisText: Color,
    surfaceFill: Color
) {
    val theme = LocalRFTheme.current
    val divisor = if (scale == 0.0) 1.0 else scale
    val scaledValues = data.flatten().mapNotNull { it.num("value")?.div(divisor) }
    val (min, max) = remember(scaledValues) { chartAxisBounds(scaledValues) }
    val span = (max - min).takeIf { it > 0.0 } ?: 1.0
    val pointCount = data.maxOfOrNull { it.size } ?: 0
    val textMeasurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val padStartPx = with(density) { CHART_Y_GUTTER.toPx() }
    val padEndPx = with(density) { 8.dp.toPx() }
    val padTopPx = with(density) { 16.dp.toPx() }
    val padBottomPx = with(density) { 8.dp.toPx() }
    val axisStyle = kitStyle(theme.size_mobile_caption, FontWeight.Normal, axisText, 1.2f)
        .copy(fontFeatureSettings = "tnum")

    fun indexForX(x: Float, totalWidth: Float): Int? {
        if (pointCount <= 0) return null
        val plotW = (totalWidth - padStartPx - padEndPx).coerceAtLeast(1f)
        val rel = ((x - padStartPx) / plotW).coerceIn(0f, 1f)
        return if (kind == "bar" || pointCount == 1) {
            (rel * pointCount).toInt().coerceIn(0, pointCount - 1)
        } else {
            kotlin.math.round(rel * (pointCount - 1)).toInt().coerceIn(0, pointCount - 1)
        }
    }

    Canvas(
        Modifier
            .fillMaxWidth()
            .height(CHART_PLOT_HEIGHT)
            .pointerInput(pointCount, kind, selectedIndex) {
                detectTapGestures { offset ->
                    val hit = indexForX(offset.x, size.width.toFloat())
                    onSelectIndex(if (hit == selectedIndex) null else hit)
                }
            }
            .pointerInput(pointCount, kind) {
                detectHorizontalDragGestures { change, _ ->
                    onSelectIndex(indexForX(change.position.x, size.width.toFloat()))
                }
            }
    ) {
        val plotLeft = padStartPx
        val plotRight = (size.width - padEndPx).coerceAtLeast(plotLeft + 1f)
        val plotW = plotRight - plotLeft
        val plotTop = padTopPx
        val plotBottom = (size.height - padBottomPx).coerceAtLeast(plotTop + 1f)
        val plotH = plotBottom - plotTop

        fun yFor(scaled: Double): Float {
            val ratio = ((scaled - min) / span).toFloat().coerceIn(0f, 1f)
            return plotBottom - ratio * plotH
        }

        val lines = 4
        val dash = PathEffect.dashPathEffect(floatArrayOf(3.dp.toPx(), 3.dp.toPx()))
        for (i in 0..lines) {
            val tickVal = min + (max - min) * (lines - i) / lines
            val y = yFor(tickVal)
            val isZero = kotlin.math.abs(tickVal) < 1e-9
            drawLine(
                color = if (isZero) base else grid,
                start = Offset(plotLeft, y),
                end = Offset(plotRight, y),
                strokeWidth = 1f,
                pathEffect = if (isZero) null else dash
            )
            val label = formatAxisNumber(tickVal)
            val layout = textMeasurer.measure(label, style = axisStyle)
            val labelX = (plotLeft - 6.dp.toPx() - layout.size.width).coerceAtLeast(0f)
            val labelY = (y - layout.size.height / 2f).coerceIn(0f, (size.height - layout.size.height).coerceAtLeast(0f))
            drawText(layout, topLeft = Offset(labelX, labelY))
        }

        val zeroY = yFor(0.0.coerceIn(min, max))
        drawLine(base, Offset(plotLeft, zeroY), Offset(plotRight, zeroY), strokeWidth = 1f)

        if (kind == "bar") {
            val count = pointCount.coerceAtLeast(1)
            val groups = data.size.coerceAtLeast(1)
            val groupW = plotW / count
            val innerW = minOf(groupW * 0.72f, groups * 28.dp.toPx())
            val gapPx = 2.dp.toPx()
            val barW = maxOf(6.dp.toPx(), (innerW - (groups - 1) * gapPx) / groups)
            val corner = CornerRadius(4.dp.toPx(), 4.dp.toPx())
            val showBarLabels = count <= 8 && groups == 1
            data.forEachIndexed { sIdx, points ->
                val color = if (sIdx == 0) first else second
                points.forEachIndexed { i, p ->
                    val scaled = (p.num("value") ?: 0.0) / divisor
                    val y = yFor(scaled)
                    val groupStart = plotLeft + i * groupW + (groupW - innerW) / 2f
                    val x = groupStart + sIdx * (barW + gapPx)
                    val top = minOf(y, zeroY)
                    val barH = maxOf(2.dp.toPx(), kotlin.math.abs(zeroY - y))
                    val alpha = if (selectedIndex != null && selectedIndex != i) 0.45f else 0.95f
                    drawRoundRect(
                        color = color.copy(alpha = alpha),
                        topLeft = Offset(x, top),
                        size = Size(barW, barH),
                        cornerRadius = corner
                    )
                    if (showBarLabels) {
                        val valText = formatAxisNumber(scaled)
                        val measured = textMeasurer.measure(valText, style = axisStyle)
                        val maxTx = (plotRight - measured.size.width).coerceAtLeast(plotLeft)
                        val tx = (x + barW / 2f - measured.size.width / 2f).coerceIn(plotLeft, maxTx)
                        val ty = (top - measured.size.height - 3.dp.toPx()).coerceAtLeast(0f)
                        drawText(measured, topLeft = Offset(tx, ty))
                    }
                }
            }
        } else {
            val count = pointCount.coerceAtLeast(1)
            fun xAt(i: Int): Float = if (count == 1) plotLeft + plotW / 2f else plotLeft + (i.toFloat() / (count - 1)) * plotW

            if (selectedIndex != null && selectedIndex in 0 until count) {
                val selX = xAt(selectedIndex)
                drawLine(grid, Offset(selX, plotTop), Offset(selX, plotBottom), strokeWidth = 1.dp.toPx(), pathEffect = dash)
            }

            data.forEachIndexed { sIdx, points ->
                val color = if (sIdx == 0) first else second
                if (points.isEmpty()) return@forEachIndexed
                val path = androidx.compose.ui.graphics.Path()
                val coords = ArrayList<Offset>(points.size)
                points.forEachIndexed { i, p ->
                    val scaled = (p.num("value") ?: 0.0) / divisor
                    val pt = Offset(xAt(i), yFor(scaled))
                    coords.add(pt)
                    if (i == 0) path.moveTo(pt.x, pt.y) else path.lineTo(pt.x, pt.y)
                }
                val effect = if (sIdx == 1) PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 3.dp.toPx())) else null
                drawPath(path, color, style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round, pathEffect = effect))
                coords.forEachIndexed { i, pt ->
                    val active = selectedIndex == i
                    val r = (if (active) 5.dp else 3.5.dp).toPx()
                    drawCircle(surfaceFill, radius = r, center = pt)
                    drawCircle(color, radius = r, center = pt, style = Stroke(width = 2.dp.toPx()))
                }
            }
        }
    }
}

@Composable
private fun XLabels(points: List<JsonObject>) {
    if (points.isEmpty()) return
    val picks = if (points.size <= 4) points.indices.toList() else listOf(0, points.size / 3, 2 * points.size / 3, points.lastIndex)
    Row(Modifier.fillMaxWidth().padding(start = CHART_Y_GUTTER), horizontalArrangement = Arrangement.SpaceBetween) {
        picks.forEach { KitMeta(trusted(points[it].str("label").orEmpty())) }
    }
}

@Composable
private fun ChartTable(series: List<JsonObject>, data: List<List<JsonObject>>, scale: Double, unit: String?, locale: Locale) {
    val theme = LocalRFTheme.current
    val labels = data.firstOrNull().orEmpty().map { trusted(it.str("label").orEmpty()) }
    val numStyle = kitStyle(theme.size_meta, FontWeight.Normal, theme.text, 1.448f, FontFamily.Monospace)
        .copy(fontFeatureSettings = "tnum")
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
            KitMeta(stringResource(R.string.card_chart_column_label), Modifier.weight(1f))
            series.forEach { s -> KitMeta(trusted(s.str("label").orEmpty()), Modifier.weight(1f), centered = false) }
        }
        labels.forEachIndexed { row, label ->
            Row(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
                KitText(label, Modifier.weight(1f), style = kitStyle(theme.size_meta, FontWeight.Normal, theme.text, 1.448f))
                data.forEach { points ->
                    val v = points.getOrNull(row)?.num("value")
                    KitText(
                        v?.let { formatNumber(it, scale, locale, unit) } ?: "",
                        Modifier.weight(1f),
                        style = numStyle,
                        textAlign = TextAlign.End
                    )
                }
            }
        }
    }
}

private enum class SortDir { Asc, Desc }

/** Table (spec 4.19): sortable, searchable (>3 rows), CSV copy, horizontal scroll, tabular numbers, row footer. */
@Composable
internal fun CardTable(node: CardNode, ctx: CardContext) {
    val theme = LocalRFTheme.current
    val context = LocalContext.current
    val columns = node.attrs.arr("columns")?.mapNotNull { (it as? JsonObject)?.str("label")?.let(::trusted) }.orEmpty()
    val rows = node.attrs.arr("rows")?.mapNotNull { it as? JsonObject }.orEmpty()
    var query by rememberSaveable(node.key) { mutableStateOf("") }
    var sortCol by rememberSaveable(node.key) { mutableStateOf<Int?>(null) }
    var sortDir by rememberSaveable(node.key) { mutableStateOf(SortDir.Asc) }
    var copied by remember(node.key) { mutableStateOf(false) }

    LaunchedEffect(copied) {
        if (copied) {
            delay(COPIED_RESET_MS)
            copied = false
        }
    }

    val displayed = remember(rows, query, sortCol, sortDir, ctx.format) {
        val trimmed = query.trim().lowercase(ctx.format)
        val filtered = if (trimmed.isEmpty()) {
            rows
        } else {
            rows.filter { row ->
                row.arr("cells")?.any { cell ->
                    cellText(cell as? JsonPrimitive, ctx.format).lowercase(ctx.format).contains(trimmed)
                } == true
            }
        }
        val col = sortCol
        if (col == null) {
            filtered
        } else {
            val mult = if (sortDir == SortDir.Asc) 1 else -1
            filtered.sortedWith { a, b ->
                val ca = a.arr("cells")?.getOrNull(col) as? JsonPrimitive
                val cb = b.arr("cells")?.getOrNull(col) as? JsonPrimitive
                compareTableCells(ca, cb, ctx.format) * mult
            }
        }
    }

    val showSearch = rows.size > 3
    val showCopy = rows.isNotEmpty() && columns.isNotEmpty()
    val copyLabel = stringResource(if (copied) R.string.card_table_copied else R.string.card_table_copy_csv)

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (showSearch || showCopy) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (showSearch) {
                    KitSearchField(
                        value = query,
                        onValue = { query = it },
                        placeholder = stringResource(R.string.card_table_search),
                        modifier = Modifier.weight(1f)
                    )
                } else {
                    Spacer(Modifier.weight(1f))
                }
                if (showCopy) {
                    Row(
                        Modifier
                            .clip(shapeOf(theme.radius_sm))
                            .border(1.dp, theme.line, shapeOf(theme.radius_sm))
                            .background(theme.surface)
                            .clickable(role = Role.Button) {
                                val csvRows = displayed.map { row ->
                                    val cells = row.arr("cells")
                                    columns.indices.map { idx -> cellText(cells?.getOrNull(idx) as? JsonPrimitive, ctx.format) }
                                }
                                val csv = tableToCsv(columns, csvRows)
                                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                clipboard?.setPrimaryClip(ClipData.newPlainText(copyLabel, csv))
                                copied = true
                            }
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        KitIcon(
                            if (copied) "check" else "copy",
                            13f,
                            if (copied) theme.success else theme.secondary
                        )
                        KitText(
                            copyLabel,
                            style = kitStyle(
                                theme.size_mobile_caption,
                                FontWeight.Medium,
                                if (copied) theme.success else theme.text,
                                1.3f
                            )
                        )
                    }
                }
            }
        }

        val shape = shapeOf(theme.radius_md)
        Box(
            Modifier
                .fillMaxWidth()
                .clip(shape)
                .background(theme.surface_white)
                .border(1.dp, theme.line, shape)
        ) {
            if (displayed.isEmpty()) {
                Box(Modifier.fillMaxWidth().height(48.dp), contentAlignment = Alignment.Center) {
                    KitMeta(stringResource(R.string.card_no_rows), centered = true)
                }
            } else if (columns.isNotEmpty()) {
                val colCount = columns.size
                val rowCount = 1 + displayed.size
                val density = LocalDensity.current
                val minColPx = with(density) { 72.dp.roundToPx() }
                val maxColPx = with(density) { 200.dp.roundToPx() }
                val dividerPx = with(density) { 1.dp.roundToPx() }.coerceAtLeast(1)
                val headerStyle = kitStyle(theme.size_meta, FontWeight.SemiBold, theme.secondary, 1.3f)
                val activeHeaderStyle = kitStyle(theme.size_meta, FontWeight.SemiBold, theme.text, 1.3f)
                val textCellStyle = kitStyle(theme.size_meta, FontWeight.Normal, theme.text, 1.448f)
                val numCellStyle = kitStyle(theme.size_meta, FontWeight.Normal, theme.text, 1.448f, FontFamily.Monospace)
                    .copy(fontFeatureSettings = "tnum")

                Box(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
                    Layout(
                        content = {
                            Box(Modifier.background(theme.surface))
                            for (r in 0 until rowCount - 1) {
                                Box(Modifier.background(if (r == 0) theme.line else theme.line_soft))
                            }
                            columns.forEachIndexed { colIdx, label ->
                                val active = sortCol == colIdx
                                Row(
                                    Modifier
                                        .clickable(role = Role.Button) {
                                            if (sortCol == colIdx) {
                                                if (sortDir == SortDir.Asc) {
                                                    sortDir = SortDir.Desc
                                                } else {
                                                    sortCol = null
                                                    sortDir = SortDir.Asc
                                                }
                                            } else {
                                                sortCol = colIdx
                                                sortDir = SortDir.Asc
                                            }
                                        }
                                        .padding(horizontal = 10.dp, vertical = 8.dp),
                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    KitText(label, style = if (active) activeHeaderStyle else headerStyle)
                                    if (active) {
                                        KitIcon(
                                            if (sortDir == SortDir.Asc) "arrow-up" else "arrow-down",
                                            12f,
                                            theme.primary
                                        )
                                    }
                                }
                            }
                            displayed.forEach { row ->
                                val cells = row.arr("cells")
                                for (colIdx in 0 until colCount) {
                                    val primitive = cells?.getOrNull(colIdx) as? JsonPrimitive
                                    val numeric = isNumericCell(primitive)
                                    Box(
                                        Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                                        contentAlignment = if (numeric) Alignment.CenterEnd else Alignment.CenterStart
                                    ) {
                                        KitText(
                                            cellText(primitive, ctx.format),
                                            style = if (numeric) numCellStyle else textCellStyle,
                                            textAlign = if (numeric) TextAlign.End else TextAlign.Start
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
                                val intrinsic = cellMeasurables[r * colCount + c]
                                    .maxIntrinsicWidth(Constraints.Infinity)
                                    .coerceIn(minColPx, maxColPx)
                                if (intrinsic > colWidths[c]) colWidths[c] = intrinsic
                            }
                        }
                        val naturalWidth = colWidths.sum()
                        val targetWidth = naturalWidth.coerceAtLeast(constraints.minWidth)
                        if (targetWidth > naturalWidth && naturalWidth > 0) {
                            val extra = targetWidth - naturalWidth
                            val perCol = extra / colCount
                            for (c in 0 until colCount) colWidths[c] += perCol
                            colWidths[colCount - 1] += extra - perCol * colCount
                        }
                        val totalWidth = colWidths.sum()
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
        }

        if (rows.isNotEmpty()) {
            KitText(
                pluralStringResource(R.plurals.card_table_rows_count, rows.size, displayed.size, rows.size),
                style = kitStyle(theme.size_mobile_caption, FontWeight.Normal, theme.secondary, 1.3f)
                    .copy(fontFeatureSettings = "tnum")
            )
        }
    }
}

private fun isNumericCell(cell: JsonPrimitive?): Boolean =
    cell != null && !cell.isString && cell.content.toDoubleOrNull()?.isFinite() == true

private fun cellText(cell: JsonPrimitive?, locale: Locale): String {
    if (cell == null) return ""
    if (cell.isString) return trusted(cell.content)
    cell.content.toLongOrNull()?.let { return java.text.NumberFormat.getIntegerInstance(locale).format(it) }
    cell.content.toDoubleOrNull()?.takeIf { it.isFinite() }?.let {
        return java.text.NumberFormat.getNumberInstance(locale).apply { maximumFractionDigits = 3 }.format(it)
    }
    return when (cell.content) {
        "true" -> "Yes"
        "false" -> "No"
        else -> cell.content
    }
}

private val CHART_Y_GUTTER = 44.dp
private val CHART_PLOT_HEIGHT = 172.dp
private const val COPIED_RESET_MS = 1600L

/** Task (spec 4.17): reported status (untrusted), progress, steps and the outcome line. No actions: the bus has no task event yet. */
@Composable
internal fun CardTask(node: CardNode, ctx: CardContext) {
    val theme = LocalRFTheme.current
    val status = node.attrs.str("status") ?: "pending"
    val owner = trusted(node.attrs.str("owner").orEmpty())
    val title = trusted(node.attrs.str("title").orEmpty())
    val requester = node.attrs.str("requester").orEmpty()
    val progress = node.attrs.long("progress")?.coerceIn(0L, 100L)?.toInt()
    val steps = node.attrs.arr("steps")?.mapNotNull { it as? JsonObject }.orEmpty()
    var showSteps by rememberSaveable(node.key) { mutableStateOf(false) }
    val tone = when (status) {
        "completed" -> theme.success
        "refused" -> theme.danger
        else -> null
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(Modifier.background(theme.surface, shapeOf(theme.radius_chip)).padding(horizontal = 8.dp, vertical = 4.dp)) {
            KitMeta(stringResource(taskStatusLabel(status)), tone = tone)
        }
        KitText(
            listOf(owner, title).filter { it.isNotEmpty() }.joinToString(" . ").let(::trusted),
            style = kitStyle(theme.size_subheading, FontWeight.SemiBold, theme.text, 1.448f)
        )
        if (requester.isNotEmpty()) KitMeta(stringResource(R.string.card_task_requested, trusted(requester)))
        if (progress != null) {
            LinearProgressIndicator(progress = {
                progress / 100f
            }, modifier = Modifier.fillMaxWidth().height(4.dp), color = theme.primary, trackColor = theme.surface)
            KitMeta("$progress %")
        } else if (status == "running") {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth().height(4.dp), color = theme.primary, trackColor = theme.surface)
        }
        if (steps.isEmpty() && status == "pending" && progress == null) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(1f, 0.7f, 0.4f).forEach { fraction ->
                    Box(Modifier.fillMaxWidth(fraction).height(12.dp).background(theme.surface, shapeOf(theme.radius_sm)))
                }
            }
        }
        val visible = if (steps.size <= INLINE_STEPS || showSteps) {
            steps
        } else {
            steps.filter {
                it.str("status") == "running" || it.str("status") == "pending"
            }.take(2)
        }
        if (steps.size > INLINE_STEPS) {
            KitButton(
                label = stringResource(R.string.card_task_steps, steps.count { it.str("status") == "completed" }, steps.size),
                onClick = { showSteps = !showSteps },
                kind = KitButtonKind.Text
            )
        }
        visible.forEach { step ->
            val current = step.str("status") == "running"
            Row(Modifier.fillMaxWidth().height(28.dp), verticalAlignment = Alignment.CenterVertically) {
                KitIcon(
                    stepGlyph(step.str("status")),
                    14f,
                    stepTint(step.str("status"), theme.text, theme.success, theme.danger, theme.control, theme.secondary)
                )
                Spacer(Modifier.width(8.dp))
                KitText(
                    trusted(step.str("text").orEmpty()),
                    style = kitStyle(
                        theme.size_secondary,
                        if (current) FontWeight.SemiBold else FontWeight.Normal,
                        if (current) theme.text else theme.secondary,
                        1.448f
                    )
                )
            }
        }
        if (status == "refused") KitMeta(stringResource(R.string.card_task_refused_body))
    }
}

private const val ICON_SIZE = 20f
private const val PATH_VIEWBOX = 24f
private const val INLINE_STEPS = 3

private fun taskStatusLabel(status: String): Int = when (status) {
    "delivered" -> R.string.card_task_delivered
    "running" -> R.string.card_task_running
    "completed" -> R.string.card_task_completed
    "refused" -> R.string.card_task_refused
    "cancelled" -> R.string.card_task_cancelled
    else -> R.string.card_task_pending
}

private fun stepGlyph(status: String?): String = when (status) {
    "completed" -> "circle-check"
    "running" -> "loader-circle"
    "refused" -> "circle-x"
    else -> "circle"
}

private fun stepTint(status: String?, text: Color, success: Color, danger: Color, control: Color, secondary: Color): Color = when (status) {
    "completed" -> success
    "running" -> text
    "refused" -> danger
    "delivered" -> secondary
    else -> control
}
